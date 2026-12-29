package com.coding.platformapi.metrics;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** All selectors use server-resolved cluster, namespace and released workload names. */
public final class AppMonitorQueries {
    private AppMonitorQueries() {}

    /** 对查询字符串中的反斜杠和引号进行转义。 */
    public static String literal(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    /** Prometheus regex is RE2. Escape regex metacharacters before escaping the quoted label value. */
    public static String names(List<String> values) {
        return literal(values.stream().map(v -> v.replaceAll("([\\\\.^$*+?()\\[\\]{}|])", "\\\\$1"))
                .collect(Collectors.joining("|")));
    }

    /** 使用 label replace 为查询结果附加标签。 */
    public static String tagged(String expression, String label, String value) {
        return "label_replace((" + expression + "),\"" + label + "\",\"" + literal(value) + "\",\"\",\"\")";
    }

    /** Preserve positive = healthy and zero = unspecified non-green for older clients.
     * Filter inactive colors before 'or' so the worst active report wins across exporters. */
    public static String elasticsearchHealth(String cluster, String namespace, List<String> pods) {
        String scope = "cluster_name=\"" + literal(cluster) + "\",namespace=\"" + literal(namespace)
                + "\",pod=~\"" + names(pods) + "\"";
        return """
                (-2 * (max(elasticsearch_cluster_health_status{color="red",%1$s}) == 1))
                or (-1 * (max(elasticsearch_cluster_health_status{color="yellow",%1$s}) == 1))
                or max(elasticsearch_cluster_health_status{color="green",%1$s})""".formatted(scope);
    }

    private static String rename(String expression, String target, String source) {
        return "label_replace((" + expression + "),\"" + target + "\",\"$1\",\"" + source + "\",\"(.+)\")";
    }

    /** Prefer waypoint in ambient mode, destination reporter in sidecar mode. Use one reporter per workload. */
    public static String http(String cluster, String namespace, List<String> workloads, boolean ingress) {
        String selector = "cluster_name=\"" + literal(cluster) + "\",destination_workload_namespace=\""
                + literal(namespace) + "\",destination_workload=~\"" + names(workloads) + "\"";
        if (ingress) {
            return httpReporter(selector + ",reporter=\"source\",source_workload_namespace=\"istio-system\",source_workload=\"external-gateway\"", true);
        }
        return "(" + httpReporter(selector + ",reporter=\"waypoint\"", false) + ") or ("
                + httpReporter(selector + ",reporter=\"destination\"", false) + ")";
    }

    private static String httpReporter(String selector, boolean ingress) {
        // 先算总请求速率，同时作为错误率分母和缺少错误样本时的补零基准。
        String traffic = rate("istio_requests_total", selector, ingress, false);
        // 按相同维度统计 5xx 请求，避免把其他响应码计入错误率。
        String errors = rate("istio_requests_total", selector + ",response_code=~\"5..\"", ingress, false);
        // 延迟直方图保留桶上界 le，后续据此计算第 95 百分位。
        String buckets = rate("istio_request_duration_milliseconds_bucket", selector, ingress, true);
        String errorRate = "((" + errors + ") or (0 * (" + traffic + "))) / (" + traffic + ") * 100";
        String latency = "histogram_quantile(0.95, " + buckets + ")";
        List<String> queries = new ArrayList<>();
        for (String[] metric : List.of(new String[]{"rps", traffic}, new String[]{"error", errorRate},
                new String[]{"p95", latency})) {
            // 入口流量按整体汇总，内部流量统一使用 workload 标签区分目标工作负载。
            String scoped = ingress ? metric[1] : rename(metric[1], "workload", "destination_workload");
            queries.add(tagged(scoped, "metric", metric[0]));
        }
        return String.join(" or ", queries);
    }

    private static String rate(String metric, String selector, boolean ingress, boolean buckets) {
        String group = ingress ? (buckets ? " by (le)" : "")
                : (buckets ? " by (destination_workload,le)" : " by (destination_workload)");
        return "sum" + group + " (rate(" + metric + "{" + selector + "}[5m]))";
    }

    /** 按控制器关系汇总工作负载指标，统计重启时还会查找窗口内的历史 ReplicaSet。 */
    public static String resources(String cluster, String namespace, List<String> workloads, int restartWindowSeconds,
                                   boolean restartsOnly) {
        String scope = "cluster_name=\"" + literal(cluster) + "\",namespace=\"" + literal(namespace) + "\"";
        String regex = names(workloads);
        String window = "[" + restartWindowSeconds + "s]";
        // 先从 Pod 找到直接控制它的 ReplicaSet，统计重启时保留窗口内的历史归属。
        String podRs = owner("kube_pod_owner{" + scope + ",owner_kind=\"ReplicaSet\",owner_is_controller=\"true\"}", window, restartsOnly);
        // 只匹配目标 Deployment 控制的 ReplicaSet，避免按 Pod 名称前缀推测归属。
        String rs = owner("kube_replicaset_owner{" + scope + ",owner_kind=\"Deployment\",owner_name=~\"" + regex + "\",owner_is_controller=\"true\"}", window, restartsOnly);
        // StatefulSet 直接控制 Pod，无需经过 ReplicaSet 关联。
        String sts = owner("kube_pod_owner{" + scope + ",owner_kind=\"StatefulSet\",owner_name=~\"" + regex + "\",owner_is_controller=\"true\"}", window, restartsOnly);
        // 统一两条归属路径的标签，后续按 Pod 名关联指标并按工作负载汇总。
        String pods = "(max by (pod,replicaset)(" + rename(podRs, "replicaset", "owner_name")
                + ") * on(replicaset) group_left(workload) max by (replicaset,workload)(" + rename(rs, "workload", "owner_name")
                + ") or max by (pod,workload)(" + rename(sts, "workload", "owner_name") + "))";
        if (restartsOnly) {
            // 将窗口内的重启增量归到对应工作负载，单独返回重启指标。
            return tagged(perWorkload("increase(kube_pod_container_status_restarts_total{" + scope + "}" + window + ")", pods), "metric", "restarts");
        }
        String container = "{" + scope + ",container!=\"\",container!=\"POD\"}";
        // 用 metric 标签区分 CPU、内存、就绪副本和期望副本，合并为一次查询。
        return String.join(" or ", tagged(perWorkload("rate(container_cpu_usage_seconds_total" + container + "[5m])", pods), "metric", "cpu"),
                tagged(perWorkload("container_memory_working_set_bytes" + container, pods), "metric", "memory"),
                tagged(replicas(scope, regex, "kube_deployment_status_replicas_ready", "kube_statefulset_status_replicas_ready"), "metric", "ready"),
                tagged(replicas(scope, regex, "kube_deployment_spec_replicas", "kube_statefulset_replicas"), "metric", "desired"));
    }

    private static String owner(String expr, String window, boolean history) {
        return history ? "last_over_time(" + expr + window + ")" : expr;
    }

    private static String perWorkload(String metric, String owners) {
        return "sum by (workload) (sum by (pod)(" + metric + ") * on(pod) group_left(workload) " + owners + ")";
    }

    private static String replicas(String scope, String regex, String depMetric, String stsMetric) {
        return "max by (workload)(" + rename(depMetric + "{" + scope + ",deployment=~\"" + regex + "\"}", "workload", "deployment")
                + " or " + rename(stsMetric + "{" + scope + ",statefulset=~\"" + regex + "\"}", "workload", "statefulset") + ")";
    }
}

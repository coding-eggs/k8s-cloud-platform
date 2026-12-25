package com.coding.platformapi.metrics;

import com.coding.platformapi.middleware.MiddlewareCatalog;

import java.util.*;
import java.util.regex.Pattern;

/** 仅复制租户页面使用的序列。先标识原始样本，再做 rate、聚合和历史查询。 */
public final class AllocationMetrics {
    private AllocationMetrics() {}

    private static final Pattern SELECTOR = Pattern.compile("([a-zA-Z_:][a-zA-Z0-9_:]*)\\{");
    static final Set<String> EDGES = Set.of("istio_requests_total", "istio_tcp_sent_bytes_total",
            "istio_request_duration_milliseconds_bucket");
    static final Set<String> METRICS = metrics();

    private static Set<String> metrics() {
        Set<String> names = new TreeSet<>(List.of(
                "container_cpu_usage_seconds_total", "container_memory_working_set_bytes",
                "container_fs_reads_bytes_total", "container_fs_writes_bytes_total",
                "container_network_receive_bytes_total", "container_network_transmit_bytes_total",
                "kube_pod_owner", "kube_replicaset_owner", "kube_job_owner",
                "kube_pod_container_status_restarts_total", "kube_pod_container_resource_requests",
                "kube_deployment_status_replicas_ready", "kube_statefulset_status_replicas_ready",
                "kube_deployment_spec_replicas", "kube_statefulset_replicas",
                "istio_tcp_received_bytes_total", "istio_tcp_connections_opened_total"));
        names.addAll(EDGES);
        for (MiddlewareCatalog.Item item : new MiddlewareCatalog().items()) {
            if (item.metrics() == null) {
                continue;
            }
            for (MiddlewareCatalog.MetricDef metric : item.metrics()) {
                if (metric.query() != null) {
                    SELECTOR.matcher(metric.query()).results().forEach(m -> names.add(m.group(1)));
                }
            }
        }
        return Collections.unmodifiableSet(names);
    }

    private static final String LABEL = "label_platform_ackcp_cloud_allocation_id";
    private static final String KSM = "job=\"kube-state-metrics\",service=\"platform-kps-kube-state-metrics\"";
    private static final String SCOPE = "platform:namespace_allocation";

    /** 业务记录规则不能写入平台归属映射、原始输入或已隔离序列。 */
    public static boolean reserved(String record) {
        return record.startsWith("platform_alloc:") || record.startsWith("platform_edge:")
                || SCOPE.equals(record) || "kube_namespace_created".equals(record)
                || "kube_namespace_labels".equals(record) || METRICS.contains(record);
    }

    /** 构造命名空间分配使用的指标规则。 */
    public static Map<String, Object> rules() {
        List<Map<String, String>> rules = new ArrayList<>();
        String labels = "kube_namespace_labels{" + KSM + "," + LABEL + "!=\"\"}";
        String created = "kube_namespace_created{" + KSM + "}";
        // 只采信同一次 KSM 抓取的标签和创建时间。存在多个归属或元数据过期时不生成映射。
        String pairs = "max by(namespace," + LABEL + ") (timestamp(" + labels
                + ") == on(namespace,instance) group_left() timestamp(" + created + "))";
        String unique = "(" + pairs + " > time() - 90) and on(namespace) (count by(namespace) ("
                + pairs + ") == 1)";
        String mapping = "max by(namespace) (" + created + ") * on(namespace) group_left(" + LABEL
                + ") ((" + unique + ") > bool 0)";
        String tagged = "label_replace(label_replace(" + mapping + ", \"platform_allocation_id\", \"$1\", \""
                + LABEL + "\", \"(.+)\"), \"platform_cluster\", \"${cluster.name}\", \"namespace\", \".+\")";
        rules.add(Map.of("record", SCOPE, "expr", "label_join(" + tagged
                + ", \"platform_scope\", \"/\", \"platform_cluster\", \"namespace\", \"platform_allocation_id\")"));
        for (String name : METRICS) {
            boolean mesh = name.startsWith("istio_");
            String key = mesh ? "destination_workload_namespace" : "namespace";
            String raw = name + "{" + key + "!=\"\"}";
            String samples = attach(raw, raw, key, false);
            rules.add(Map.of("record", "platform_alloc:" + name, "expr", samples));
            if (EDGES.contains(name)) {
                rules.add(Map.of("record", "platform_edge:" + name,
                        "expr", attach(samples, raw, "source_workload_namespace", true)));
            }
        }
        return Map.of("platform-allocation", Map.of("groups", List.of(
                Map.of("name", "platform.allocation", "rules", rules))));
    }

    private static String attach(String series, String raw, String key, boolean source) {
        String scope = SCOPE;
        if (!"namespace".equals(key)) {
            scope = "label_replace(" + scope + ", \"" + key + "\", \"$1\", \"namespace\", \"(.+)\")";
        }
        if (source) {
            scope = "label_replace(" + scope + ", \"platform_source_scope\", \"$1\", \"platform_scope\", \"(.+)\")";
        }
        String join = " on(" + key + ") group_left";
        String fields = source ? "platform_source_scope" : "platform_scope,platform_allocation_id";
        // 以原始采样时间检查两个端点。乘以 1 保持计数器值，防止旧样本带入新空间的速率窗口。
        String tagged = "(" + series + ") *" + join + "(" + fields + ") (" + scope + " > bool 0)";
        return "(" + tagged + ") and ignoring(platform_source_scope,platform_scope,platform_allocation_id) "
                + "(timestamp(" + raw + ") >" + join + "() " + scope + ")";
    }
}

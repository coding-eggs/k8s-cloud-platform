package com.coding.platformapi.metrics;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.platformapi.metrics.model.PromResult;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.*;

/** Aggregates matched historical observations, including the controller relationship at each observation. */
public final class ExpansionUsage {
    private ExpansionUsage() {}

    /**
     * 扩容用量样本的标签维度。
     *
     * @param metric 指标名
     * @param pod Pod 名称
     * @param replicaset ReplicaSet 名称
     * @param job 任务标签值
     * @param ownerKind 所属资源类型
     * @param ownerName 所属资源名称
     */
    public record Labels(String metric, String pod, String replicaset, @JsonProperty("job_name") String job,
                         @JsonProperty("owner_kind") String ownerKind, @JsonProperty("owner_name") String ownerName) {}
    /**
     * 统计中的观测缺口。
     *
     * @param workload 工作负载标识
     * @param gap 资源请求量减去实际用量的平均值，保留正负号
     * @param samples 该工作负载参与计算的有效采样次数
     */
    @Schema(description = "工作负载的资源请求量与实际用量的平均差值及采样次数")
    public record Gap(
            @Schema(description = "工作负载标识") String workload,
            @Schema(description = "资源请求量减去实际用量的平均值，保留正负号") double gap,
            @Schema(description = "该工作负载参与计算的有效采样次数") long samples) {}
    /**
     * 单项资源的用量统计。
     *
     * @param mean 平均用量
     * @param peak 峰值用量
     * @param samples 样本数
     * @param first 首次采样时间
     * @param last 末次采样时间
     * @param missingRequest 缺少资源请求的数量
     * @param missingUsage 缺少用量数据的数量
     * @param workloads 工作负载缺口明细
     */
    @Schema(name = "ExpansionUsageResource", description = "单项资源的用量统计与采样缺失情况")
    public record Resource(
            @Schema(description = "平均用量") Double mean,
            @Schema(description = "峰值用量") Double peak,
            @Schema(description = "样本数") int samples,
            @Schema(description = "首次采样时间") Long first,
            @Schema(description = "末次采样时间") Long last,
            @Schema(description = "缺少资源请求的数量") int missingRequest,
            @Schema(description = "缺少用量数据的数量") int missingUsage,
            @Schema(description = "工作负载缺口明细") List<Gap> workloads) {}
    /**
     * 用量历史及采样信息。
     *
     * @param start 统计起始时间
     * @param end 统计结束时间
     * @param step 采样步长
     * @param expected 预期采样点数
     * @param cpu CPU 用量统计
     * @param memory 内存用量统计
     */
    @Schema(description = "CPU 和内存的历史用量及采样范围")
    public record History(
            @Schema(description = "统计起始时间") long start,
            @Schema(description = "统计结束时间") long end,
            @Schema(description = "采样步长") int step,
            @Schema(description = "预期采样点数") int expected,
            @Schema(description = "CPU 用量统计") Resource cpu,
            @Schema(description = "内存用量统计") Resource memory) {}

    /** 构造扩容用量查询。 */
    static String query(String cluster, String namespace) {
        String scope = "cluster_name=\"" + AppMonitorQueries.literal(cluster) + "\",namespace=\""
                + AppMonitorQueries.literal(namespace) + "\"";
        String containers = "{" + scope + ",container!=\"\",container!=\"POD\",pod!=\"\"}";
        String podTotals = "{" + scope + ",container=\"\",pod!=\"\"}";
        List<String> parts = new ArrayList<>();
        // Some kubelets only expose the Pod cgroup. Prefer named containers when both are present.
        String cpu = "sum by (pod) (max by (pod,container,cpu) (rate(container_cpu_usage_seconds_total" + containers + "[5m])))"
                + " or on (pod) sum by (pod) (max by (pod,cpu) (rate(container_cpu_usage_seconds_total" + podTotals + "[5m])))";
        String memory = "sum by (pod) (max by (pod,container) (container_memory_working_set_bytes" + containers + "))"
                + " or on (pod) max by (pod) (container_memory_working_set_bytes" + podTotals + ")";
        parts.add(tag(cpu, "cpu"));
        parts.add(tag(memory, "memory"));
        for (String resource : List.of("cpu", "memory")) {
            parts.add(tag("sum by (pod) (max by (pod,container) (kube_pod_container_resource_requests{"
                    + scope + ",resource=\"" + resource + "\"}))", resource + "Request"));
        }
        String selector = "{" + scope + ",owner_is_controller=\"true\"}";
        // 查询 Pod 的直接控制器，作为每个采样点判断资源归属的起点。
        parts.add(tag("max by (pod,owner_kind,owner_name) (kube_pod_owner" + selector + ")", "podOwner"));
        // 通过 ReplicaSet 的上级控制器将不同批次的 Pod 用量归到同一工作负载。
        parts.add(tag("max by (replicaset,owner_kind,owner_name) (kube_replicaset_owner" + selector + ")", "rsOwner"));
        // 补充 Job 的上级归属，没有上级记录时仍按 Job 汇总。
        parts.add(tag("max by (job_name,owner_kind,owner_name) (kube_job_owner" + selector + ")", "jobOwner"));
        return String.join(" or ", parts);
    }

    private static String tag(String expr, String metric) {
        return AppMonitorQueries.tagged(expr, "metric", metric);
    }

    /** 关联用量序列及其归属信息。 */
    private static class Frame {
        final Map<String, String> owners = new HashMap<>();
        final Map<String, Map<String, Double>> series = new HashMap<>();

        void accept(Labels labels, double value) {
            String key = switch (labels.metric()) {
                case "podOwner" -> "Pod/" + labels.pod();
                case "rsOwner" -> "ReplicaSet/" + labels.replicaset();
                case "jobOwner" -> "Job/" + labels.job();
                default -> null;
            };
            if (key != null) {
                if (value == 1 && labels.ownerKind() != null && labels.ownerName() != null) {
                    owners.merge(key, labels.ownerKind() + "/" + labels.ownerName(),
                            (a, b) -> a.equals(b) ? a : "归属不明/" + key);
                }
            } else if (labels.pod() != null) {
                series.computeIfAbsent(labels.metric(), ignored -> new HashMap<>()).put(labels.pod(), value);
            }
        }

        String workload(String pod) {
            // 先找 Pod 的直接控制器，再向上查一层。没有上级记录时按直接控制器汇总。
            String controller = owners.get("Pod/" + pod);
            if (controller == null) {
                return "未归属/" + pod;
            }
            return owners.getOrDefault(controller, controller);
        }
    }

    /** 合并各观测点的资源用量。 */
    static History aggregate(long start, long end, int step, List<PromResult<Labels>> rows) {
        NavigableMap<Long, Frame> frames = new TreeMap<>();
        for (PromResult<Labels> row : rows) {
            if (row.getMetric() == null || row.getMetric().metric() == null || row.getValues() == null) {
                continue;
            }
            for (List<String> point : row.getValues()) {
                // 单个采样缺失或格式错误不影响同一序列的其他时间点。
                addObservation(frames, row.getMetric(), point, start, end);
            }
        }
        return new History(start, end, step, (int) ((end - start) / step) + 1,
                summarize(frames, "cpu"), summarize(frames, "memory"));
    }

    /** 只将窗口内的有限数值计入同一时刻的汇总。 */
    private static void addObservation(NavigableMap<Long, Frame> frames, Labels labels, List<String> point,
                                       long start, long end) {
        if (point == null || point.size() < 2 || point.get(0) == null || point.get(1) == null) {
            return;
        }
        try {
            long time = (long) Double.parseDouble(point.get(0));
            double value = Double.parseDouble(point.get(1));
            if (time >= start && time <= end && Double.isFinite(value)) {
                frames.computeIfAbsent(time, ignored -> new Frame()).accept(labels, value);
            }
        } catch (NumberFormatException ignored) {
            // 无法解析的采样按缺失处理。
        }
    }

    /** 按资源汇总样本，分别统计总量与各分组的观测值。 */
    private static Resource summarize(NavigableMap<Long, Frame> frames, String resource) {
        DoubleSummaryStatistics totals = new DoubleSummaryStatistics();
        Map<String, DoubleSummaryStatistics> differences = new HashMap<>();
        int missingRequest = 0;
        int missingUsage = 0;
        Long first = null;
        Long last = null;
        for (Map.Entry<Long, Frame> sample : frames.entrySet()) {
            Frame frame = sample.getValue();
            Map<String, Double> used = frame.series.getOrDefault(resource, Map.of());
            Map<String, Double> requested = frame.series.getOrDefault(resource + "Request", Map.of());
            // 只要有声明请求量的 Pod 缺少用量，就跳过该时刻的空间合计，避免低估实际用量。
            if (!used.isEmpty() && used.keySet().containsAll(requested.keySet())) {
                totals.accept(used.values().stream().mapToDouble(Double::doubleValue).sum());
                if (first == null) {
                    first = sample.getKey();
                }
                last = sample.getKey();
            }
            Map<String, Double> gaps = new HashMap<>();
            Set<String> incomplete = new HashSet<>();
            Set<String> pods = new HashSet<>(used.keySet());
            pods.addAll(requested.keySet());
            for (String pod : pods) {
                String workload = frame.workload(pod);
                if (!used.containsKey(pod)) {
                    missingUsage++;
                    incomplete.add(workload);
                } else if (!requested.containsKey(pod)) {
                    missingRequest++;
                    incomplete.add(workload);
                } else {
                    gaps.merge(workload, requested.get(pod) - used.get(pod), Double::sum);
                }
            }
            // 同一采样时刻，参与统计的 Pod 缺少请求量或用量，就舍弃该工作负载在这一时刻的差值。
            gaps.keySet().removeAll(incomplete);
            gaps.forEach((name, gap) -> differences.computeIfAbsent(name, k -> new DoubleSummaryStatistics()).accept(gap));
        }
        // 先按工作负载计算请求量减用量的平均值，再按绝对值取前五名。返回值保留正负号。
        List<Gap> largest = differences.entrySet().stream()
                .map(e -> new Gap(e.getKey(), e.getValue().getAverage(), e.getValue().getCount()))
                .sorted(Comparator.<Gap>comparingDouble(g -> Math.abs(g.gap())).reversed().thenComparing(Gap::workload))
                .limit(5).toList();
        int count = (int) totals.getCount();
        return new Resource(count == 0 ? null : totals.getAverage(), count == 0 ? null : totals.getMax(),
                count, first, last, missingRequest, missingUsage, largest);
    }
}

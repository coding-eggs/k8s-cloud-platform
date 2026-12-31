package com.coding.platformapi.metrics;

import com.coding.common.models.k8s.dto.NodeGpuDTO.DeviceMemory;
import com.coding.platformapi.metrics.model.PromResult;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

/** 提取设备显存的最新采样值。 */
final class GpuMemorySamples {
    /**
     * 识别设备与指标序列的标签。
     *
     * @param metric 指标名
     * @param uuid GPU 唯一标识
     * @param partition GPU 分区
     * @param namespace 命名空间名称
     * @param pod Pod 名称
     * @param container 容器名称
     * @param exportedNamespace 导出指标中的命名空间
     * @param exportedPod 导出指标中的 Pod 名称
     * @param exportedContainer 导出指标中的容器名称
     */
    record Labels(@JsonProperty("__name__") String metric, @JsonProperty("UUID") @JsonAlias("gpu_uuid") String uuid,
                  @JsonProperty("GPU_I_ID") @JsonAlias("gpu_i_id") String partition,
                  @JsonAlias("pod_namespace") String namespace, @JsonAlias("pod_name") String pod,
                  @JsonAlias("container_name") String container, @JsonProperty("exported_namespace") String exportedNamespace,
                  @JsonProperty("exported_pod") String exportedPod, @JsonProperty("exported_container") String exportedContainer) {
        String workload() {
            return Objects.toString(exportedNamespace, namespace) + "/" + Objects.toString(exportedPod, pod)
                    + "/" + Objects.toString(exportedContainer, container);
        }
    }

    /** 同一采样点的指标及关联工作负载。 */
    private static final class Sample {
        final Map<String, Long> metrics = new HashMap<>();
        final Set<String> workloads = new TreeSet<>();
    }

    private GpuMemorySamples() {}

    /** 按设备与采样时间归并显存数据，筛选与绑定关系匹配的样本。 */
    static List<DeviceMemory> latest(List<PromResult<Labels>> series, Set<String> bound) {
        Map<String, NavigableMap<Long, Sample>> samples = new TreeMap<>();
        for (PromResult<Labels> row : series) {
            Labels labels = row.getMetric();
            if (labels == null || labels.uuid() == null || !labels.uuid().startsWith("GPU-")
                    || labels.partition() != null || row.getValues() == null) {
                continue;
            }
            for (List<String> point : row.getValues()) {
                // 按设备和毫秒时间戳归组，只关联实际绑定的容器。
                addSample(samples, labels, point, bound);
            }
        }
        List<DeviceMemory> result = new ArrayList<>();
        samples.forEach((uuid, values) -> {
            // 按 GPU 取最新采样时刻。该时刻缺失的显存指标保留为空，不从旧采样补值。
            Map.Entry<Long, Sample> last = values.lastEntry();
            Map<String, Long> v = last.getValue().metrics;
            result.add(new DeviceMemory(uuid, v.get("DCGM_FI_DEV_FB_TOTAL"), v.get("DCGM_FI_DEV_FB_USED"),
                    v.get("DCGM_FI_DEV_FB_FREE"), Instant.ofEpochMilli(last.getKey()).toString(), last.getValue().workloads));
        });
        return result;
    }

    /** 跳过不能精确表示为毫秒或整数的采样，避免污染最新时刻的显存值。 */
    private static void addSample(Map<String, NavigableMap<Long, Sample>> samples, Labels labels,
                                  List<String> point, Set<String> bound) {
        if (point.size() != 2) {
            return;
        }
        try {
            long millis = new BigDecimal(point.get(0)).movePointRight(3).longValueExact();
            long value = new BigDecimal(point.get(1)).longValueExact();
            if (value < 0 || value > Integer.MAX_VALUE) {
                return;
            }
            Sample sample = samples.computeIfAbsent(labels.uuid(), unused -> new TreeMap<>())
                    .computeIfAbsent(millis, unused -> new Sample());
            sample.metrics.put(labels.metric(), value);
            if (bound.contains(labels.workload())) {
                sample.workloads.add(labels.workload());
            }
        } catch (NumberFormatException | ArithmeticException ignored) {
            // 无效时间、非整数计数和溢出样本不参与汇总。
        }
    }
}

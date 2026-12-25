package com.coding.platformapi.metrics;

import com.coding.common.models.k8s.dto.NodeGpuDTO.DeviceMemory;
import com.coding.platformapi.metrics.model.PromResult;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;

final class GpuMemorySamples {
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

    private static final class Sample {
        final Map<String, Long> metrics = new HashMap<>();
        final Set<String> workloads = new TreeSet<>();
    }

    private GpuMemorySamples() {}

    static List<DeviceMemory> latest(List<PromResult<Labels>> series, Set<String> bound) {
        Map<String, NavigableMap<Long, Sample>> samples = new TreeMap<>();
        for (PromResult<Labels> row : series) {
            Labels labels = row.getMetric();
            if (labels == null || labels.uuid() == null || !labels.uuid().startsWith("GPU-")
                    || labels.partition() != null || row.getValues() == null) {
                continue;
            }
            for (List<String> point : row.getValues()) {
                if (point.size() != 2) {
                    continue;
                }
                try {
                    long millis = new BigDecimal(point.get(0)).movePointRight(3).longValueExact();
                    long value = new BigDecimal(point.get(1)).longValueExact();
                    if (value < 0 || value > Integer.MAX_VALUE) {
                        continue;
                    }
                    Sample sample = samples.computeIfAbsent(labels.uuid(), unused -> new TreeMap<>())
                            .computeIfAbsent(millis, unused -> new Sample());
                    sample.metrics.put(labels.metric(), value);
                    if (bound.contains(labels.workload())) {
                        sample.workloads.add(labels.workload());
                    }
                } catch (NumberFormatException | ArithmeticException ignored) {
                    // NaN, invalid DCGM counters, or malformed samples.
                }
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
}

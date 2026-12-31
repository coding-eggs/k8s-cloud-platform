package com.coding.platformapi.metrics;

import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.platformapi.metrics.model.PromResult;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证显存样本按设备、时间及容器的匹配。 */
class GpuMemorySamplesTest {
    private PromResult<GpuMemorySamples.Labels> metric(String uuid, String name, String time, String value, String pod) {
        PromResult<GpuMemorySamples.Labels> result = new PromResult<GpuMemorySamples.Labels>();
        result.setMetric(new GpuMemorySamples.Labels("DCGM_FI_DEV_FB_" + name, uuid, null,
                "exporter", "exporter", "exporter", "team", pod, "app"));
        result.setValues(List.of(List.of(time, value)));
        return result;
    }

    @Test
    void joinsOnlySameDeviceAndSampleAndCrossChecksTheContainer() {
        List<NodeGpuDTO.DeviceMemory> samples = GpuMemorySamples.latest(List.of(
                metric("GPU-1", "USED", "1700000001.25", "1200", "train"),
                metric("GPU-1", "FREE", "1700000001.25", "23000", "train"),
                metric("GPU-1", "TOTAL", "1700000000", "24564", "old"),
                metric("GPU-2", "USED", "1700000001.25", "0", "old"),
                metric("GPU-3", "FREE", "1700000001.25", "NaN", "train")), Set.of("team/train/app"));
        assertThat(samples).hasSize(2);
        NodeGpuDTO.DeviceMemory device = samples.getFirst();
        assertThat(device.totalMiB()).isNull();
        assertThat(device.usedMiB()).isEqualTo(1200L);
        assertThat(device.freeMiB()).isEqualTo(23000L);
        assertThat(device.workloads()).containsExactly("team/train/app");
        assertThat(device.sampledAt()).isEqualTo("2023-11-14T22:13:21.250Z");
        assertThat(samples.getLast().workloads()).isEmpty();
    }

    /** 不可精确转换的时间和越界的计数不参与最新采样选择。 */
    @Test
    void invalidSamplesDoNotReplaceTheMostRecentUsablePoint() {
        List<NodeGpuDTO.DeviceMemory> devices = GpuMemorySamples.latest(List.of(
                metric("GPU-a", "USED", "12.001", "42", "train"),
                metric("GPU-a", "USED", "13.0001", "5", "train"),
                metric("GPU-a", "USED", "14", "-1", "train"),
                metric("GPU-a", "USED", "15", "2147483648", "train"),
                metric("GPU-a", "FREE", "16", "42.3", "train")), Set.of());
        assertThat(devices).singleElement().satisfies(device -> {
            assertThat(device.usedMiB()).isEqualTo(42L);
            assertThat(device.freeMiB()).isNull();
            assertThat(device.sampledAt()).isEqualTo("1970-01-01T00:00:12.001Z");
        });
    }
}

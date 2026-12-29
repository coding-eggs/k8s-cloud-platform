package com.coding.k8sserver.services;

import com.coding.k8sserver.KubernetesApiFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 读取已分配量失败仍为未知，下一次能重新采集，不能缓存为零。 */
@ExtendWith(OutputCaptureExtension.class)
class GpuReadSnapshotsTest {
    @Test
    void podReadFailureIsDiagnosticAndNotAnEmptySnapshot(CapturedOutput output) throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuReadSnapshots snapshots = new GpuReadSnapshots();
            api.forbid("/api/v1/pods");
            assertThat(snapshots.allocated("c1", api.client)).isNull();
            api.get("/api/v1/pods", Map.of("kind", "PodList", "apiVersion", "v1",
                    "metadata", Map.of("resourceVersion", "42"), "items", List.of()));
            assertThat(snapshots.allocated("c1", api.client)).isEmpty();
            assertThat(output.getAll()).contains("GPU", "KubernetesClientException").doesNotContain("Forbidden");
        }
    }
}

package com.coding.k8sserver.components;

import com.coding.k8sserver.helm.ChartBundle;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 镜像清单：遍历内置 chart，把上游镜像与平台 Harbor 地址都列出来。
 *
 * <p>清单与改写共用一套识别口径，所以「列出来的」就是「会被改写的」。
 */
class ChartImageCatalogServiceTest {

    private final ChartImageCatalogService service =
            new ChartImageCatalogService(new ChartBundle("src/main/resources/charts"));

    @Test
    void listsImagesWithTheirMirroredAddress() {
        List<com.coding.common.models.k8s.dto.ImageListItemDTO> items =
                service.list("harbor.ackcp.cloud", "");

        assertThat(items).as("内置 chart 至少有一批镜像").hasSizeGreaterThan(20);
        assertThat(items).allSatisfy(item -> {
            assertThat(item.getChart()).doesNotContain("/harbor/");   // harbor 自己永远官方
            assertThat(item.getMirrored()).startsWith("harbor.ackcp.cloud/");
        });
        assertThat(items.stream().map(com.coding.common.models.k8s.dto.ImageListItemDTO::getUpstream))
                .anyMatch(u -> u.contains("registry.k8s.io/metrics-server"));
    }

    @Test
    void csiDriverNfsImagesAreListedWithTheirHostAndTag() {
        // repository 写成 /sig-storage/x、主机在 image.baseRepo：不拼回去，清单就没法拿来同步 Harbor
        List<String> upstream = service.list("harbor.ackcp.cloud", "").stream()
                .filter(item -> item.getChart().contains("csi-driver-nfs"))
                .map(com.coding.common.models.k8s.dto.ImageListItemDTO::getUpstream)
                .toList();

        assertThat(upstream).hasSize(7).allMatch(u -> u.startsWith("registry.k8s.io/sig-storage/") && u.contains(":"));
        assertThat(upstream).contains("registry.k8s.io/sig-storage/snapshot-controller:v8.6.0");
    }

    @Test
    void gpuListUsesThePinnedImagesIncludingOsSpecificDriversAndTheBundledNfdVersion() {
        var gpu = service.list("harbor.example:8443", "custom").stream()
                .filter(item -> item.getChart().contains("/gpu-operator/")).toList();
        assertThat(gpu).allSatisfy(item -> assertThat(item.getMirrored())
                .isEqualTo("harbor.example:8443/custom/" + item.getUpstream()));
        assertThat(gpu.stream().map(item -> item.getUpstream())).containsExactlyInAnyOrder(
                "nvcr.io/nvidia/gpu-operator:v26.7.3",
                "docker.io/nvidia/cuda:12.4.1-devel-ubuntu22.04",
                "registry.k8s.io/nfd/node-feature-discovery:v0.20.1",
                "nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.1",
                "nvcr.io/nvidia/k8s/dcgm-exporter:4.7.0-4.9.0-distroless",
                "nvcr.io/nvidia/cloud-native/k8s-driver-manager:v0.12.1",
                "nvcr.io/nvidia/driver:595.91.07-ubuntu22.04",
                "nvcr.io/nvidia/driver:595.91.07-ubuntu24.04",
                "nvcr.io/nvidia/driver:595.91.07-ubuntu26.04");
    }

    @Test
    void tektonListsOperatorAndPinnedRuntimeImagesWithoutDisabledPruner() {
        var images = service.list("harbor.test", "team").stream()
                .filter(item -> item.getChart().contains("/tekton-operator/")).toList();
        assertThat(images).hasSize(26).allSatisfy(item -> assertThat(item.getMirrored())
                .isEqualTo("harbor.test/team/" + item.getUpstream()));
        assertThat(images.stream().map(item -> item.getUpstream()))
                .anyMatch(image -> image.contains("/entrypoint-") && image.contains("v1.15.3@sha256:"))
                .anyMatch(image -> image.startsWith("cgr.dev/chainguard/busybox@sha256:"))
                .noneMatch(image -> image.contains("plumbing/tkn"));
    }

    @Test
    void withoutARegistryMirroredEqualsUpstream() {
        List<com.coding.common.models.k8s.dto.ImageListItemDTO> items = service.list(null, null);

        assertThat(items).isNotEmpty().allSatisfy(item ->
                assertThat(item.getMirrored()).isEqualTo(item.getUpstream()));
    }
}

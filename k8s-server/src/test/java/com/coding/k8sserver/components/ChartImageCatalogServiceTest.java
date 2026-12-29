package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ImageListItemDTO;
import com.coding.k8sserver.helm.ChartBundle;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 镜像清单：遍历内置 chart，把上游镜像与平台 Harbor 地址都列出来。
 *
 * <p>清单与改写共用一套识别口径，所以「列出来的」就是「会被改写的」。
 */
class ChartImageCatalogServiceTest {

    private final ChartImageCatalogService service =
            new ChartImageCatalogService(new ChartBundle("src/main/resources/charts"));

    /** 损坏的 values 只影响一个 Chart，诊断不输出配置、绝对目录或镜像凭据。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void invalidValuesKeepOtherImagesAndLogOnlyTheChart(@TempDir Path dir, CapturedOutput output)
            throws IOException {
        Path root = Files.createDirectory(dir.resolve("private-location"));
        Path bad = Files.createDirectories(root.resolve("components/bad/chart"));
        Path good = Files.createDirectories(root.resolve("components/good/chart"));
        Files.writeString(bad.resolve("values.yaml"), "credentials: [private-value\n");
        Files.writeString(good.resolve("values.yaml"), "image: demo.example/app/api:v1\n");
        ChartImageCatalogService isolated = new ChartImageCatalogService(new ChartBundle(root.toString()));

        assertThat(isolated.list(null, null)).extracting(ImageListItemDTO::getUpstream)
                .containsExactly("demo.example/app/api:v1");
        assertThat(output.getAll()).contains("components/bad/chart/values.yaml")
                .doesNotContain("private-value", "private-location");
    }

    @Test
    void listsImagesWithTheirMirroredAddress() {
        List<ImageListItemDTO> items =
                service.list("harbor.ackcp.cloud", "");

        assertThat(items).as("内置 chart 至少有一批镜像").hasSizeGreaterThan(20);
        assertThat(items).allSatisfy(item -> {
            assertThat(item.getChart()).doesNotContain("/harbor/");   // harbor 自己永远官方
            assertThat(item.getMirrored()).startsWith("harbor.ackcp.cloud/");
        });
        assertThat(items.stream().map(ImageListItemDTO::getUpstream))
                .anyMatch(u -> u.contains("registry.k8s.io/metrics-server"));
    }

    @Test
    void csiDriverNfsImagesAreListedWithTheirHostAndTag() {
        // repository 写成 /sig-storage/x、主机在 image.baseRepo：不拼回去，清单就没法拿来同步 Harbor
        List<String> upstream = service.list("harbor.ackcp.cloud", "").stream()
                .filter(item -> item.getChart().contains("csi-driver-nfs"))
                .map(ImageListItemDTO::getUpstream)
                .toList();

        assertThat(upstream).hasSize(7).allMatch(u -> u.startsWith("registry.k8s.io/sig-storage/") && u.contains(":"));
        assertThat(upstream).contains("registry.k8s.io/sig-storage/snapshot-controller:v8.6.0");
    }

    @Test
    void gpuListUsesThePinnedImagesIncludingOsSpecificDriversAndTheBundledNfdVersion() {
        List<ImageListItemDTO> gpu = service.list("harbor.example:8443", "custom").stream()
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
        List<ImageListItemDTO> images = service.list("harbor.test", "team").stream()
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
        List<ImageListItemDTO> items = service.list(null, null);

        assertThat(items).isNotEmpty().allSatisfy(item ->
                assertThat(item.getMirrored()).isEqualTo(item.getUpstream()));
    }

    @Test
    void walkFailureDoesNotExposeChartDirectory(@TempDir Path dir) throws IOException {
        ChartBundle bundle = mock(ChartBundle.class);
        when(bundle.root()).thenReturn(dir);
        ChartImageCatalogService service = new ChartImageCatalogService(bundle);
        try (MockedStatic<Files> files = mockStatic(Files.class)) {
            files.when(() -> Files.isDirectory(dir)).thenReturn(true);
            files.when(() -> Files.walk(dir)).thenThrow(new IOException("private-path"));
            assertThatThrownBy(() -> service.list("host", "project"))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("遍历")
                    .hasMessageNotContaining("private-path");
        }
    }
}

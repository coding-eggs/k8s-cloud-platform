package com.coding.k8sserver.chart;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ChartApplyRequestDTO;
import com.coding.common.models.k8s.dto.ChartApplyResultDTO;
import com.coding.common.models.k8s.dto.ChartInspectRequestDTO;
import com.coding.common.models.k8s.dto.ChartPreviewRequestDTO;
import com.coding.common.models.k8s.dto.ChartPreviewResultDTO;
import com.coding.common.models.k8s.dto.ChartRefDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.helm.HelmValuesFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** 验证安装预览中阻断项的返回。 */
class ChartInstallServiceTest {

    @TempDir
    Path tmp;

    private final HelmRunner helm = mock(HelmRunner.class);
    private final ChartFetcher fetcher = mock(ChartFetcher.class);
    private final ClusterScopeIndex scopes = mock(ClusterScopeIndex.class);
    private final KubernetesClientFactory clients =
            mock(KubernetesClientFactory.class);

    private final ChartInstallService service = new ChartInstallService(helm, fetcher, scopes, clients);

    private ChartRefDTO chart() {
        ChartRefDTO c = new ChartRefDTO();
        c.setSource("HARBOR");
        c.setRef("oci://harbor/demo/web");
        c.setChartName("web");
        c.setVersion("1.0.0");
        return c;
    }

    private void chartRenders(String manifest) throws Exception {
        Path tgz = tmp.resolve("web-1.0.0.tgz");
        Files.writeString(tgz, "x");
        when(fetcher.fetch(any())).thenReturn(new ChartFetcher.FetchedChart(tgz, "sha256:abc"));
        when(scopes.forCluster(anyString())).thenReturn((apiVersion, kind) -> Scope.NAMESPACED);
        when(helm.render(anyString(), any(), any(), anyString()))
                .thenReturn(new HelmResult(true, 0, manifest));
        // apply 走带 upgrade 标志的重载（复审 I4）
        when(helm.render(anyString(), any(), any(), anyString(), ArgumentMatchers.anyBoolean()))
                .thenReturn(new HelmResult(true, 0, manifest));
    }

    /** 清理包文件失败不掩盖原始错误，也不把本地路径写入服务日志。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void temporaryChartCleanupPreservesTheOriginalFailure(CapturedOutput output) throws Exception {
        Path archive = Files.createDirectory(tmp.resolve("private-chart-path"));
        Files.writeString(archive.resolve("unremoved"), "content");
        when(fetcher.fetch(any())).thenReturn(new ChartFetcher.FetchedChart(archive, "sha256:abc"));
        IllegalStateException failure = new IllegalStateException("inspect failure");
        when(helm.showValues(archive)).thenThrow(failure);
        ChartInspectRequestDTO req = new ChartInspectRequestDTO();
        req.setChart(chart());

        assertThatThrownBy(() -> service.inspect(req)).isSameAs(failure);
        assertThat(output.getAll()).contains("Chart", "DirectoryNotEmptyException")
                .doesNotContain("private-chart-path");
    }

    @Test
    void previewReturnsBlockingViolationForCrossNamespace() throws Exception {
        chartRenders("""
                apiVersion: v1
                kind: Service
                metadata:
                  name: svc
                  namespace: other
                """);
        when(clients.adminKubeconfig("c1")).thenReturn("kc");

        ChartPreviewRequestDTO req = new ChartPreviewRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("demo");
        req.setStrict(false);
        req.setChart(chart());
        req.setValues("a: 1\n");

        ChartPreviewResultDTO result = service.preview(req);

        assertThat(result.getViolations())
                .anyMatch(v -> v.getType().equals("CROSS_NAMESPACE") && "BLOCK".equals(v.getSeverity()));
    }

    @Test
    void applyStopsWhenPreviewHasBlockingViolation() throws Exception {
        chartRenders("""
                apiVersion: rbac.authorization.k8s.io/v1
                kind: ClusterRole
                metadata:
                  name: r
                """);
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(scopes.forCluster("c1")).thenReturn((apiVersion, kind) -> Scope.CLUSTER);

        ChartApplyRequestDTO req = new ChartApplyRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("demo");
        req.setReleaseName("app-1");
        req.setStrict(true);
        req.setChart(chart());
        req.setValues("a: 1\n");
        req.setLabels(Map.of());

        assertThatThrownBy(() -> service.apply(req))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("CLUSTER_SCOPED");
    }

    @Test
    void applyReinspectsWhatHelmActuallyApplied() throws Exception {
        String manifest = """
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: web
                  namespace: demo
                """;
        chartRenders(manifest);
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(scopes.forCluster("c1")).thenReturn((apiVersion, kind) -> Scope.NAMESPACED);
        when(helm.apply(anyString(), any(), any(), eq("app-1"), eq("demo"),
                any(HelmRunner.InstallOptions.class)))
                .thenReturn(new HelmResult(true, 0, "release deployed"));
        when(helm.manifest(anyString(), eq("app-1"), eq("demo")))
                .thenReturn(new HelmResult(true, 0, manifest));

        ChartApplyRequestDTO req = new ChartApplyRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("demo");
        req.setReleaseName("app-1");
        req.setStrict(false);
        req.setChart(chart());
        req.setValues("a: 1\n");
        req.setLabels(Map.of());

        ChartApplyResultDTO result = service.apply(req);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getViolations()).isEmpty();   // 复核结果来自 helm get manifest，不是预渲染
    }

    @Test
    void valuesFailureKeepsArchiveCleanupAndHidesThePath() throws Exception {
        chartRenders("");
        ChartPreviewRequestDTO request = new ChartPreviewRequestDTO();
        request.setChart(chart());
        request.setValues("private-values");
        try (MockedStatic<HelmValuesFile> values = mockStatic(HelmValuesFile.class)) {
            values.when(() -> HelmValuesFile.write("values-", "private-values"))
                    .thenThrow(new IOException("private-values-path"));
            assertThatThrownBy(() -> service.preview(request)).isInstanceOf(CloudPlatformException.class)
                    .hasMessageContaining("values").hasMessageNotContaining("private-");
        }
        assertThat(tmp.resolve("web-1.0.0.tgz")).doesNotExist();
    }

    /** Chart 执行失败后，状态与明细不能把可能含凭据的 Helm 输出返回给用户。 */
    @Test
    void chartFailureKeepsStatusAndOmitsProcessOutput() throws Exception {
        chartRenders("apiVersion: v1\nkind: ConfigMap\nmetadata:\n  name: app");
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.apply(anyString(), any(), any(), eq("app-1"), eq("demo"), any(HelmRunner.InstallOptions.class)))
                .thenReturn(new HelmResult(false, 1, "private-helm-output"));
        ChartApplyRequestDTO req = new ChartApplyRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("demo");
        req.setReleaseName("app-1");
        req.setChart(chart());
        req.setValues("a: 1");
        req.setLabels(Map.of());

        ChartApplyResultDTO result = service.apply(req);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("失败").doesNotContain("private-");
        assertThat(result.getLogTail()).isEqualTo(result.getMessage());
    }
}

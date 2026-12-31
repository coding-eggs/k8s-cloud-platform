package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareOperatorResources;
import com.coding.common.models.middleware.MiddlewareOperatorStatusDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.middleware.MiddlewareOperatorInstaller.WorkloadStatus;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.Answers;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证区分安装是否完成和部分副本能否继续提供服务。 */
class MiddlewareOperatorInstallerTest {

    private final HelmRunner helm = mock(HelmRunner.class);
    private final ChartBundle charts = mock(ChartBundle.class);
    private final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);

    private final MiddlewareOperatorInstaller installer =
            new MiddlewareOperatorInstaller(helm, charts, clients, new MiddlewareOperatorCatalog()) {
                @Override
                CustomResourceDefinition crdOrNull(
                        KubernetesClient client, String name) {
                    return null;   // 预检：CRD 都不存在
                }
            };

    /** 写入参数失败时还没有调用 Helm，创建方负责移除没有交给安装流程的文件。 */
    @Test
    void partialOperatorValuesAreRemovedBeforeDispatch(@TempDir Path directory) throws IOException {
        Path partial = Files.writeString(directory.resolve("operator.yaml"), "partial");
        when(charts.chartDir(eq("middleware"), eq("redis"), any())).thenReturn(directory);
        when(clients.getAdminClient("c1")).thenReturn(mock(KubernetesClient.class, Answers.RETURNS_DEEP_STUBS));
        try (MockedStatic<Files> files = Mockito.mockStatic(Files.class)) {
            files.when(() -> Files.createTempFile("mw-operator-", ".yaml")).thenReturn(partial);
            files.when(() -> Files.writeString(eq(partial), any(CharSequence.class))).thenThrow(new IOException("write"));
            files.when(() -> Files.deleteIfExists(partial)).thenCallRealMethod();
            assertThatThrownBy(() -> installer.installHelm("c1", "redis")).hasMessageContaining("临时");
        }
        assertThat(partial).doesNotExist();
        Mockito.verifyNoInteractions(helm);
    }

    /** 即使输出很短，也只返回可信的处理结果或退出码，不透出 Helm 输出。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void failedInstallExposesOnlyApprovedHints(boolean recovered, @TempDir Path chart, CapturedOutput output) {
        when(charts.chartDir(eq("middleware"), eq("redis"), any())).thenReturn(chart);
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.apply(eq("kc"), eq(chart), any(), any(), any(), any(HelmRunner.InstallOptions.class)))
                .thenReturn(new HelmResult(false, 1, "private-operator-output", recovered ? "已恢复上一版本" : null));

        assertThatThrownBy(() -> installer.installHelm("c1", "redis"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
                    assertThat(error.getMsg()).isEqualTo(recovered ? "Operator 安装失败：已恢复上一版本"
                            : "Operator 安装失败（退出码 1）");
                });
        assertThat(output.getAll()).doesNotContain("private-operator-output");
    }

    @Test
    void installUsesThePinnedReleaseNameAndNamespace() throws Exception {
        Path chart = Files.createTempDirectory("chart");
        when(charts.chartDir("middleware", "redis", new MiddlewareOperatorCatalog().require("redis").chartVersion()))
                .thenReturn(chart);
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.apply(eq("kc"), eq(chart), any(), eq("platform-middleware-redis"),
                eq("platform-middleware-system"), any(HelmRunner.InstallOptions.class)))
                .thenReturn(new HelmResult(true, 0, "deployed"));

        KubernetesClient kube = mock(KubernetesClient.class,
                Answers.RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("c1")).thenReturn(kube);

        installer.installHelm("c1", "redis");

        verify(helm).apply(eq("kc"), eq(chart), any(), eq("platform-middleware-redis"),
                eq("platform-middleware-system"), any(HelmRunner.InstallOptions.class));
    }

    @Test
    void statusIsReadyWhenManifestWorkloadsAreReady() {
        MiddlewareOperatorInstaller installer = new MiddlewareOperatorInstaller(helm, charts, clients,
                new MiddlewareOperatorCatalog()) {
            @Override
            CustomResourceDefinition crdOrNull(
                    KubernetesClient client, String name) {
                return mock(CustomResourceDefinition.class);
            }

            @Override
            WorkloadStatus workloadStatus(KubernetesClient client, String kind, String name) {
                return "strimzi-cluster-operator".equals(name) ? new WorkloadStatus(1, 1, false) : WorkloadStatus.UNKNOWN;
            }
        };
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.manifest("kc", "platform-middleware-kafka", "platform-middleware-system"))
                .thenReturn(new HelmResult(true, 0, """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: strimzi-cluster-operator
                        ---
                        apiVersion: v1
                        kind: Service
                        metadata:
                          name: ignored
                        """));

        MiddlewareOperatorStatusDTO status = installer.status("c1", "kafka");

        assertThat(status.isInstalled()).isTrue();
        assertThat(status.isReady()).isTrue();
        assertThat(status.isAvailable()).isTrue();
        MiddlewareOperatorResources resources = status.getOperatorResources();
        assertThat(resources.releaseName()).isEqualTo("platform-middleware-kafka");
        assertThat(resources.releaseNamespace()).isEqualTo(MiddlewareOperatorCatalog.NAMESPACE);
        assertThat(resources.requiredCrds()).contains("kafkas.kafka.strimzi.io");
        assertThat(resources.releaseState().name()).isEqualTo("PRESENT");
    }

    /** 前一个工作负载已就绪，后一个文档损坏时不能用残缺清单验收或开通实例。 */
    @ParameterizedTest
    @ValueSource(strings = {
            "kind: StatefulSet\nmetadata: {name: helper}\nspec: [private-payload",
            "kind: Deployment\nmetadata: {}",
            "kind: StatefulSet\nmetadata: {name: '   '}",
            "kind: Deployment\nmetadata: {name: [private-payload]}",
            "metadata: {name: private-payload}",
            "kind: Deployment\nmetadata: {name: helper}\n--- # third\nkind: Deployment\nspec: [private-payload"
    })
    @ExtendWith(OutputCaptureExtension.class)
    void brokenDocumentsBlockReadinessAndCreation(String broken, CapturedOutput output) {
        MiddlewareOperatorStatusDTO status = statusWithReadyController("---\n" + broken);

        assertThat(status.isInstalled()).isTrue();
        assertThat(status.getOperatorResources().releaseState().name()).isEqualTo("PRESENT");
        assertThat(status.isAvailable()).isFalse();
        assertThat(status.isReady()).isFalse();
        assertThat(status.getMessage()).contains("清单").doesNotContain("private-payload");
        assertThat(output.getAll()).contains("清单").doesNotContain("private-payload");
    }

    /** Helm 分隔符、空段、注释和非工作负载不应阻塞正常验收。 */
    @Test
    void emptyAndCommentDocumentsDoNotBlockAReadyController() {
        MiddlewareOperatorStatusDTO status = statusWithReadyController(
                "--- # notes\r\n# empty\r\n---\r\n---\r\nkind: Service\r\nmetadata: {name: metrics}\r\n");
        assertThat(status.isReady()).isTrue();
        assertThat(status.isAvailable()).isTrue();
    }

    private MiddlewareOperatorStatusDTO statusWithReadyController(String suffix) {
        MiddlewareOperatorInstaller ready = new MiddlewareOperatorInstaller(helm, charts, clients,
                new MiddlewareOperatorCatalog()) {
            @Override
            CustomResourceDefinition crdOrNull(KubernetesClient client, String name) {
                return mock(CustomResourceDefinition.class);
            }

            @Override
            WorkloadStatus workloadStatus(KubernetesClient client, String kind, String name) {
                return new WorkloadStatus(1, 1, "StatefulSet".equals(kind));
            }
        };
        String manifest = "kind: Deployment\nmetadata: {name: controller}\n" + suffix;
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.manifest("kc", "platform-middleware-redis", "platform-middleware-system"))
                .thenReturn(new HelmResult(true, 0, manifest));
        return ready.status("c1", "redis");
    }

    @Test
    void allRequiredWorkloadsMustServeButPartialReplicasDoNotCompleteInstallation() {
        WorkloadStatus deployment = WorkloadStatus.of(new DeploymentBuilder()
                .withNewSpec().withReplicas(2).endSpec().withNewStatus().withReadyReplicas(1).endStatus().build());
        WorkloadStatus statefulSet = WorkloadStatus.of(new StatefulSetBuilder()
                .withNewSpec().withReplicas(3).endSpec().withNewStatus().withReadyReplicas(2).endStatus().build());
        /** 允许测试在两次状态查询之间切换工作负载的就绪情况。 */
        class WorkloadInstaller extends MiddlewareOperatorInstaller {
            WorkloadStatus second = statefulSet;

            WorkloadInstaller(HelmRunner helm, ChartBundle charts, KubernetesClientFactory clients) {
                super(helm, charts, clients, new MiddlewareOperatorCatalog());
            }

            @Override
            CustomResourceDefinition crdOrNull(
                    KubernetesClient client, String name) {
                return mock(CustomResourceDefinition.class);
            }

            @Override
            WorkloadStatus workloadStatus(KubernetesClient client, String kind, String name) {
                return "Deployment".equals(kind) ? deployment : second;
            }
        }
        WorkloadInstaller installer = new WorkloadInstaller(helm, charts, clients);
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.manifest(any(), any(), any())).thenReturn(new HelmResult(true, 0, """
                kind: Deployment
                metadata: {name: controller}
                ---
                kind: StatefulSet
                metadata: {name: helper}
                """));
        MiddlewareOperatorStatusDTO status = installer.status("c1", "redis");
        assertThat(status.isReady()).isFalse();
        assertThat(status.isAvailable()).isTrue();
        assertThat(status.getMessage()).contains("部分就绪", "1/2", "2/3", "仍可创建实例");

        installer.second = new WorkloadStatus(0, 2, true);
        MiddlewareOperatorStatusDTO offline = installer.status("c1", "redis");
        assertThat(offline.isAvailable()).isFalse();
        assertThat(offline.getMessage()).doesNotContain("仍可创建");
        assertThat(this.installer.status("c1", "redis").isAvailable()).isFalse(); // 缺少必需 CRD
    }

    @Test
    void scaledToZeroUnknownOrDeletingWorkloadsCannotServeNewInstances() {
        assertThat(new WorkloadStatus(1, 0, false).available()).isFalse();
        assertThat(new WorkloadStatus(null, 1, true).available()).isFalse();
        assertThat(new WorkloadStatus(1, null, true).available()).isFalse();
        assertThat(WorkloadStatus.of(new DeploymentBuilder()
                .withNewMetadata().withDeletionTimestamp("2026-12-20T10:00:00Z").endMetadata()
                .withNewSpec().withReplicas(1).endSpec().withNewStatus().withReadyReplicas(1).endStatus().build())
                .available()).isFalse();
        WorkloadStatus surge = new WorkloadStatus(3, 2, false);
        assertThat(surge.available()).isTrue();
        assertThat(surge.complete()).isFalse();
    }

    @Test
    void statusReportsMissingRelease() {
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.manifest(any(), any(), any())).thenReturn(new HelmResult(false, 1, "release: not found"));

        MiddlewareOperatorStatusDTO status = installer.status("c1", "redis");

        assertThat(status.isInstalled()).isFalse();
        assertThat(status.isReady()).isFalse();
        assertThat(status.isAvailable()).isFalse();
        assertThat(status.getMessage()).contains("尚未安装");
    }

    @Test
    void failedHelmProbeIsNotEvidenceOfUninstall() {
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.manifest(any(), any(), any())).thenReturn(new HelmResult(false, 1, "context deadline exceeded"));
        MiddlewareOperatorStatusDTO status = installer.status("c1", "redis");
        assertThat(status.getOperatorResources().releaseState().name()).isEqualTo("UNKNOWN");
        assertThat(status.getMessage()).doesNotContain("尚未安装");
    }

    @Test
    void legacyCrdsWithoutAReleaseAreNotReportedInstalled() {
        // 真集群验证：ECK 的 CRD 是 51 天前别人装的、operator 早已不在；
        // 只看 CRD 存在会把这一条误报成「已安装」，卡片上的按钮语义就反了
        MiddlewareOperatorInstaller installer = new MiddlewareOperatorInstaller(helm, charts, clients,
                new MiddlewareOperatorCatalog()) {
            @Override
            CustomResourceDefinition crdOrNull(
                    KubernetesClient client, String name) {
                return mock(CustomResourceDefinition.class);
            }
        };
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.manifest(any(), any(), any())).thenReturn(new HelmResult(false, 1, "release: not found"));

        MiddlewareOperatorStatusDTO status = installer.status("c1", "elasticsearch");
        assertThat(status.getOperatorResources().releaseState().name()).isEqualTo("MISSING");

        assertThat(status.isInstalled()).isFalse();
        assertThat(status.isReady()).isFalse();
        assertThat(status.getMessage()).contains("尚未安装");
    }

    @Test
    void unannotatedCrdsAreRejectedForChartsThatShipCrdsInTemplates() {
        MiddlewareOperatorInstaller installer = installerWithCrd(Map.of(), Map.of());
        when(clients.getAdminClient("c1")).thenReturn(
                mock(KubernetesClient.class));

        assertThatThrownBy(() -> installer.assertCrdsNotForeign("c1",
                new MiddlewareOperatorCatalog().require("postgresql")))
                .hasMessageContaining("拒绝接管");
    }

    @Test
    void unannotatedCrdsAreAllowedForChartsThatShipCrdsInCrdsDir() {
        // Helm 的 crds/ 目录不打 release 注解：这类 CRD 卸载后仍在，
        // 若一律当"外部 CRD"拒掉，平台就再也装不回来了（真集群踩过：首次安装失败后重装被挡）
        MiddlewareOperatorInstaller installer = installerWithCrd(Map.of(), Map.of());
        when(clients.getAdminClient("c1")).thenReturn(
                mock(KubernetesClient.class));

        for (String code : List.of("rabbitmq", "mysql", "redis", "kafka")) {
            MiddlewareOperatorCatalog.Entry entry = new MiddlewareOperatorCatalog().require(code);
            assertThat(Path.of("src/main/resources/charts/middleware", code, entry.chartVersion(), "chart/crds"))
                    .isDirectory();
            installer.assertCrdsNotForeign("c1", entry);
        }
    }

    @Test
    void crdsOwnedByAnotherReleaseAreAlwaysRejected() {
        MiddlewareOperatorInstaller installer =
                installerWithCrd(Map.of(), Map.of("meta.helm.sh/release-name", "someone-else"));
        when(clients.getAdminClient("c1")).thenReturn(
                mock(KubernetesClient.class));

        for (String code : List.of("rabbitmq", "mysql", "redis", "kafka")) {
            assertThatThrownBy(() -> installer.assertCrdsNotForeign("c1",
                    new MiddlewareOperatorCatalog().require(code)))
                    .hasMessageContaining("另一个 Helm release");
        }
    }

    private MiddlewareOperatorInstaller installerWithCrd(Map<String, String> labels, Map<String, String> annotations) {
        return new MiddlewareOperatorInstaller(helm, charts, clients, new MiddlewareOperatorCatalog()) {
            @Override
            CustomResourceDefinition crdOrNull(
                    KubernetesClient client, String name) {
                CustomResourceDefinition crd = mock(CustomResourceDefinition.class);
                ObjectMeta meta = new ObjectMeta();
                meta.setLabels(labels);
                meta.setAnnotations(annotations);
                when(crd.getMetadata()).thenReturn(meta);
                return crd;
            }
        };
    }

    @Test
    void helmChartLabelVersionIsParsed() {
        // 工作负载标签 helm.sh/chart = <chart 名>-<版本>，用来判断「有没有升级可做」
        assertThat(MiddlewareOperatorInstaller.versionOf("eck-operator-3.5.0")).isEqualTo("3.5.0");
        assertThat(MiddlewareOperatorInstaller.versionOf("redis-operator-0.27.0")).isEqualTo("0.27.0");
        assertThat(MiddlewareOperatorInstaller.versionOf("cloudnative-pg-0.29.1")).isEqualTo("0.29.1");
        assertThat(MiddlewareOperatorInstaller.versionOf("no-version-here")).isNull();
        assertThat(MiddlewareOperatorInstaller.versionOf(null)).isNull();
    }

    @Test
    void unknownCodeIsRejected() {
        assertThatThrownBy(() -> installer.install("c1", "minio"))
                .hasMessageContaining("不支持");
    }

    @Test
    void failedHelmReportsTheStageAndExitCode(@TempDir Path chart) {
        when(charts.chartDir(any(), any(), any())).thenReturn(chart);
        when(clients.adminKubeconfig("c1")).thenReturn("kc");
        when(helm.apply(any(), any(), any(), any(), any(), any(HelmRunner.InstallOptions.class)))
                .thenReturn(new HelmResult(false, 1, "Error: chart requires kubeVersion"));

        assertThatThrownBy(() -> installer.install("c1", "redis"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessage("Operator 安装失败（退出码 1）")
                .hasMessageNotContaining("chart requires kubeVersion");
    }

    // ---------- 镜像来源（2026-10-28） ----------

    @Test
    void mysqlRendersHarborRepositoryAndWatchesTenantNamespaces() {
        MiddlewareOperatorCatalog.Entry entry = new MiddlewareOperatorCatalog().require("mysql");
        Path chart = Path.of("src/main/resources/charts/middleware/mysql", entry.chartVersion(), "chart");
        assertThat(chart.resolve("crds/crd.yaml")).isRegularFile();

        String values = installer.operatorValues(chart, entry, "harbor.ackcp.cloud", "");
        JsonNode yaml = YAMLMapper.builder().build().readTree(values);
        assertThat(yaml.at("/image/repository").asString())
                .isEqualTo("harbor.ackcp.cloud/docker.io/percona/percona-server-mysql-operator");
        assertThat(yaml.path("watchAllNamespaces").asBoolean()).isTrue();
    }

    @Test
    void milvusOperatorUsesTheBundledVersionInHarbor() {
        MiddlewareOperatorCatalog.Entry entry = new MiddlewareOperatorCatalog().require("milvus");
        Path chart = Path.of("src/main/resources/charts/middleware/milvus", entry.chartVersion(), "chart");
        String values = installer.operatorValues(chart, entry, "harbor.ackcp.cloud", "");
        JsonNode yaml = YAMLMapper.builder().build().readTree(values);
        assertThat(yaml.at("/image/repository").asString()).isEqualTo("harbor.ackcp.cloud/docker.io/milvusdb/milvus-operator");
        assertThat(yaml.at("/image/tag").asString()).isEqualTo("v" + entry.chartVersion());
        assertThat(yaml.path("enableWebhook").asBoolean(true)).isFalse();
    }

    @Test
    void operatorValuesCarryTheMirroredWorkloadImage() throws Exception {
        Path chart = Files.createTempDirectory("chart");
        Files.writeString(chart.resolve("values.yaml"),
                "rabbitmqImage:\n  registry: docker.io\n  repository: library/rabbitmq\n  tag: 4.1.0\n");
        MiddlewareOperatorCatalog.Entry entry = new MiddlewareOperatorCatalog().require("rabbitmq");

        String values = installer.operatorValues(chart, entry, "harbor.ackcp.cloud", "platform");

        // Operator chart 的 values 里也带着 workload 镜像 —— 只改 CR 里的镜像不够
        assertThat(values).contains("harbor.ackcp.cloud/platform")
                .contains("docker.io/library/rabbitmq");
    }

    @Test
    void operatorValuesAreMirroredEvenWhenProjectIsBlank() throws Exception {
        // 「一个上游一个项目」之后 project 常态就是空串，**启用开关只有 host**。
        // 之前把 project 也当开关，中间件 operator 的镜像在空 project 下全部没改写
        // —— 装出来的 operator 还是从 docker.io 拉（2026-10-29 审计发现）
        Path chart = Files.createTempDirectory("chart");
        Files.writeString(chart.resolve("values.yaml"),
                "rabbitmqImage:\n  registry: docker.io\n  repository: library/rabbitmq\n  tag: 4.1.0\n");
        MiddlewareOperatorCatalog.Entry entry = new MiddlewareOperatorCatalog().require("rabbitmq");

        String values = installer.operatorValues(chart, entry, "harbor.ackcp.cloud", "");

        assertThat(values).contains("harbor.ackcp.cloud").contains("docker.io/library/rabbitmq");
    }

    @Test
    void operatorValuesAreUntouchedWithoutARegistry() {
        MiddlewareOperatorCatalog.Entry entry = new MiddlewareOperatorCatalog().require("rabbitmq");
        String base = entry.helmValues() == null ? "" : entry.helmValues();

        assertThat(installer.operatorValues(Path.of("/nonexistent"), entry, null, null)).isEqualTo(base);
        assertThat(installer.operatorValues(Path.of("/nonexistent"), entry, "", "")).isEqualTo(base);
    }

    /** 单个损坏的 YAML 文档不影响前后两个工作负载的识别。 */
    @Test
    void malformedManifestItemDoesNotHideOtherWorkloads() {
        String manifest = """
                kind: Deployment
                metadata: { name: one }
                ---
                broken: [
                ---
                kind: Service
                metadata: { name: ignored }
                ---
                kind: StatefulSet
                metadata: { name: two }
                """;
        MiddlewareOperatorInstaller.WorkloadManifest parsed = installer.workloadsOf(manifest);
        assertThat(parsed.complete()).isFalse();
        assertThat(parsed.workloads()).extracting(MiddlewareOperatorInstaller.Workload::name)
                .containsExactly("one", "two");
    }

}

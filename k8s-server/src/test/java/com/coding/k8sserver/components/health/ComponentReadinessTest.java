package com.coding.k8sserver.components.health;

import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证不同发布类型的就绪检查路径。 */
class ComponentReadinessTest {
    private static final String DS = """
            apiVersion: apps/v1
            kind: DaemonSet
            metadata: {name: exporter, annotations: null}
            """;
    private static final String DS_PATH = "/apis/apps/v1/namespaces/monitor/daemonsets/exporter";
    private static final String REVISIONS_PATH = "/apis/apps/v1/namespaces/monitor/controllerrevisions";
    private static final String PROM = """
            ---
            apiVersion: monitoring.coreos.com/v1
            kind: Prometheus
            metadata: {name: main, namespace: monitor}
            """;
    private static final String PROM_PATH = "/apis/monitoring.coreos.com/v1/namespaces/monitor/prometheuses/main";
    private KubernetesApiFixture api;

    @BeforeEach
    void setUp() throws IOException {
        api = new KubernetesApiFixture();
        api.get("/api/v1/nodes", Map.of("kind", "NodeList", "apiVersion", "v1", "items",
                List.of(node("master", "True"), node("n1", "True"), node("n2", "True"), node("gpu", "Unknown"))));
        api.get(DS_PATH, exporter("exporter"));
        // 默认夹具中，三个在线副本和离线节点上的副本都属于控制器的当前版本。
        api.get(REVISIONS_PATH, Map.of("kind", "ControllerRevisionList", "apiVersion", "apps/v1",
                "items", List.of(Map.of("revision", 5, "metadata", Map.of(
                        "labels", Map.of("controller-revision-hash", "current"),
                        "ownerReferences", List.of(Map.of("uid", "ds", "controller", true)))))));
        api.get("/api/v1/namespaces/monitor/pods", Map.of("kind", "PodList", "apiVersion", "v1", "items",
                List.of(pod("master", true), pod("n1", true), pod("n2", true), pod("gpu", false))));
    }

    private static Object exporter(String name) {
        return Map.of("apiVersion", "apps/v1", "kind", "DaemonSet",
                "metadata", Map.of("name", name, "uid", "ds", "generation", 3),
                "status", Map.of("observedGeneration", 3, "desiredNumberScheduled", 4, "currentNumberScheduled", 4,
                        "updatedNumberScheduled", 4, "numberReady", 3, "numberAvailable", 3, "numberMisscheduled", 0));
    }

    @AfterEach
    void close() {
        api.close();
    }

    private static Object node(String name, String state) {
        return Map.of("metadata", Map.of("name", name, "uid", name + "-id"), "status",
                Map.of("conditions", List.of(Map.of("type", "Ready", "status", state,
                        "reason", "True".equals(state) ? "KubeletReady" : "NodeStatusUnknown"))));
    }

    private static Object pod(String node, boolean ready) {
        return Map.of("metadata", Map.of("name", "exporter-" + node,
                        "labels", Map.of("controller-revision-hash", "current"),
                        "ownerReferences", List.of(Map.of("uid", "ds", "controller", true))),
                "spec", Map.of("nodeName", node), "status", Map.of("phase", "Running",
                        "conditions", List.of(Map.of("type", "Ready", "status", ready ? "True" : "False"),
                                Map.of("type", "ContainersReady", "status", "True"))));
    }

    /** 控制器上报全部更新后仍需核实在线 Pod 的版本，读取被拒不能降级为安装成功。 */
    @Test
    void rollingUpdateRequiresRevisionAccessForOfflineExemption() {
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", DS);
        api.forbid(REVISIONS_PATH);
        HelmResult denied = wait.await(DS, Duration.ZERO);
        assertThat(denied.ok()).isFalse();
        assertThat(denied.output()).isEqualTo("无权读取 DaemonSet/exporter");
    }

    /** 手动删除策略允许沿用已有副本，不依赖修订记录权限，仍需报告被豁免的节点。 */
    @Test
    void onDeleteReportsOfflineNodeWithoutReadingRevisions() {
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", DS);
        api.forbid(REVISIONS_PATH);
        api.get(DS_PATH, Map.of("apiVersion", "apps/v1", "kind", "DaemonSet",
                "metadata", Map.of("name", "exporter", "uid", "ds", "generation", 3),
                "spec", Map.of("updateStrategy", Map.of("type", "OnDelete")),
                "status", Map.of("observedGeneration", 3, "desiredNumberScheduled", 4, "currentNumberScheduled", 4,
                        "numberReady", 3, "numberAvailable", 3, "numberMisscheduled", 0)));
        HelmResult result = wait.await(DS, Duration.ZERO);
        assertThat(result.ok()).as(result.output()).isTrue();
        assertThat(result.output()).contains("gpu", "离线");
    }

    @Test
    void keepsHelmWatcherForOtherChartsHealthyClustersAndUnknownNodeState() {
        assertThat(ComponentReadiness.prepare(api.client, "monitor", PROM)).isNull();
        api.get("/api/v1/nodes", Map.of("kind", "NodeList", "apiVersion", "v1", "items", List.of(node("n1", "True"))));
        assertThat(ComponentReadiness.prepare(api.client, "monitor", DS)).isNull();
        api.forbid("/api/v1/nodes");
        assertThat(ComponentReadiness.prepare(api.client, "monitor", DS)).isNull();
    }

    @Test
    void checksPrometheusEvenWhenOnlyOneOfflineExporterIsMissing() {
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", DS);
        String manifest = "WARNING: test\n---\n" + DS + PROM;
        HelmResult missing = wait.await(manifest, Duration.ZERO);
        assertThat(missing.ok()).isFalse();
        assertThat(missing.output()).contains("Prometheus", "main");
        api.get(PROM_PATH, prometheus("False"));
        assertThat(wait.await(manifest, Duration.ZERO).ok()).isFalse();
        api.get(PROM_PATH, prometheus("True"));
        HelmResult result = wait.await(manifest, Duration.ZERO);
        assertThat(result.ok()).isTrue();
        assertThat(result.output()).contains("gpu", "离线");
        api.forbid("/api/v1/namespaces/monitor/pods");
        assertThat(wait.await(manifest, Duration.ZERO).ok()).isFalse();
    }

    /** 即使本轮等待时间已经用完，403 仍应直接报告权限问题，不能按暂未就绪处理。 */
    @Test
    void forbiddenResourceStopsBeforeTimeoutOrLaterResources() {
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", DS);
        api.forbid(DS_PATH);
        HelmResult denied = wait.await(DS + PROM, Duration.ZERO);
        assertThat(denied.ok()).isFalse();
        assertThat(denied.output()).isEqualTo("无权读取 DaemonSet/exporter");
    }

    /** 非 403 的读取异常进入重试路径，超时提示保留第一个问题资源、命名空间和错误码。 */
    @Test
    void transientReadFailureKeepsResourceAndCodeInTimeout() {
        KubernetesClient client = Mockito.mock(KubernetesClient.class, AdditionalAnswers.delegatesTo(api.client));
        Mockito.doThrow(new KubernetesClientException("conflict", 409, null)).when(client).apps();
        ComponentReadiness wait = ComponentReadiness.prepare(client, "monitor", DS);

        HelmResult result = wait.await(DS, Duration.ZERO);

        assertThat(result.ok()).isFalse();
        assertThat(result.output()).isEqualTo("等待组件就绪超时。DaemonSet monitor/exporter 暂时无法读取状态，错误码 409");
    }

    /** 读取异常需要重试时中断本线程，检查等待立即结束且中断标记得到恢复。 */
    @Test
    void interruptedRetryRestoresInterruptFlag() {
        KubernetesClient client = Mockito.mock(KubernetesClient.class, AdditionalAnswers.delegatesTo(api.client));
        Mockito.doAnswer(call -> {
            Thread.currentThread().interrupt();
            throw new KubernetesClientException("conflict", 409, null);
        }).when(client).apps();
        ComponentReadiness wait = ComponentReadiness.prepare(client, "monitor", DS);
        try {
            HelmResult result = wait.await(DS, Duration.ofSeconds(5));
            assertThat(result.ok()).isFalse();
            assertThat(result.output()).isEqualTo("组件就绪检查已中断");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            // 不把中断状态带给同一测试线程后续执行的用例。
            Thread.interrupted();
        }
    }

    /** 清单中的 Hook 不参与验收。普通资源按清单顺序检查，缺失命名空间时沿用发布的命名空间。 */
    @Test
    void waitsForFirstPendingResourceAndExcludesHelmHooks() {
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", DS);
        String hook = DS.replace("annotations: null", "annotations: {helm.sh/hook: post-install}");
        assertThat(wait.await(hook, Duration.ZERO).output()).contains("未找到可核验的工作负载");
        api.absent(DS_PATH);
        api.forbid(PROM_PATH);
        HelmResult pending = wait.await(DS + PROM, Duration.ZERO);
        assertThat(pending.ok()).isFalse();
        assertThat(pending.output()).contains("等待组件就绪超时", "DaemonSet monitor/exporter", "等待控制器上报状态");
    }

    private Object prometheus(String available) {
        return Map.of("apiVersion", "monitoring.coreos.com/v1", "kind", "Prometheus",
                "metadata", Map.of("name", "main", "generation", 8),
                "status", Map.of("conditions", List.of(Map.of("type", "Available", "status", available,
                        "observedGeneration", 8), Map.of("type", "Reconciled", "status", "True", "observedGeneration", 8))));
    }

    @Test
    void checksBundledPrometheusChartWithOfflineExporter(@TempDir Path tmp) throws Exception {
        try {
            new ProcessBuilder("helm", "version", "--short").start().waitFor();
        } catch (IOException missingHelm) {
            Assumptions.abort("本机未安装 Helm");
        }
        HelmResult rendered = new HelmRunner("helm", Duration.ofSeconds(30)).renderComponent(
                "apiVersion: v1\nkind: Config\nclusters: []\ncontexts: []\nusers: []\n",
                Path.of("src/main/resources/charts/components/prometheus-operator/92.10.1/chart"),
                Files.writeString(tmp.resolve("values.yaml"), "{}\n"), "platform-kps", "monitor", true);
        assertThat(rendered.ok()).isTrue();
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", rendered.output());
        assertThat(wait).isNotNull();
        String alertmanager = null;
        for (GenericKubernetesResource r : ManifestApplier.parse(rendered.output())) {
            String name = r.getMetadata().getName();
            String ns = Objects.requireNonNullElse(r.getMetadata().getNamespace(), "monitor");
            Map<String, ?> meta = Map.of("name", name, "generation", 1);
            switch (r.getKind()) {
                case "DaemonSet" -> api.get("/apis/apps/v1/namespaces/" + ns + "/daemonsets/" + name, exporter(name));
                case "Service" -> api.get("/api/v1/namespaces/" + ns + "/services/" + name,
                        Map.of("kind", "Service", "apiVersion", "v1", "metadata", meta, "spec", Map.of("clusterIP", "None")));
                case "Deployment" -> api.get("/apis/apps/v1/namespaces/" + ns + "/deployments/" + name,
                        Map.of("kind", "Deployment", "apiVersion", "apps/v1", "metadata", meta, "spec", Map.of("replicas", 1),
                                "status", Map.of("observedGeneration", 1, "replicas", 1, "updatedReplicas", 1,
                                        "availableReplicas", 1, "readyReplicas", 1)));
                case "Prometheus" -> api.get("/apis/monitoring.coreos.com/v1/namespaces/" + ns + "/prometheuses/" + name,
                        prometheus("True"));
                case "Alertmanager" -> alertmanager = "/apis/monitoring.coreos.com/v1/namespaces/" + ns + "/alertmanagers/" + name;
            }
        }
        assertThat(alertmanager).isNotNull();
        assertThat(wait.await(rendered.output(), Duration.ZERO).output()).contains("Alertmanager");
        api.get(alertmanager, Map.of("kind", "Alertmanager", "apiVersion", "monitoring.coreos.com/v1",
                "metadata", Map.of("generation", 1), "status", Map.of("conditions",
                        List.of(Map.of("type", "Available", "status", "True", "observedGeneration", 1)))));
        HelmResult result = wait.await(rendered.output(), Duration.ZERO);
        assertThat(result.ok()).as(result.output()).isTrue();
        assertThat(result.output()).contains("gpu", "离线");
    }

    @Test
    void offlineOnlyPluginDoesNotClaimGpuAvailabilityOrSkipTheControllerCheck() {
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", DS);
        api.get(DS_PATH, Map.of("apiVersion", "apps/v1", "kind", "DaemonSet",
                "metadata", Map.of("name", "exporter", "uid", "ds", "generation", 1),
                "status", Map.of("observedGeneration", 1, "desiredNumberScheduled", 1, "currentNumberScheduled", 1,
                        "updatedNumberScheduled", 0, "numberReady", 0, "numberMisscheduled", 0)));
        api.get("/api/v1/namespaces/monitor/pods", Map.of("kind", "PodList", "apiVersion", "v1",
                "items", List.of(pod("gpu", false))));
        String manifest = DS + """
                ---
                apiVersion: nvidia.com/v1alpha1
                kind: GPUCluster
                metadata: {name: gpu-cluster}
                """;
        String path = "/apis/nvidia.com/v1alpha1/gpuclusters/gpu-cluster";
        for (String state : List.of("notReady", "ready")) {
            api.get(path, Map.of("apiVersion", "nvidia.com/v1alpha1", "kind", "GPUCluster",
                    "metadata", Map.of("name", "gpu-cluster"), "status", Map.of("state", state)));
            HelmResult result = wait.await(manifest, Duration.ZERO);
            assertThat(result.ok()).isEqualTo("ready".equals(state));
            assertThat(result.output()).contains(result.ok() ? "仍不可用" : "GPUCluster");
        }
    }

    @Test
    void deploymentMustFinishRollingOutAndPvcMustBind() {
        String manifest = DS + """
                ---
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: operator}
                ---
                apiVersion: v1
                kind: PersistentVolumeClaim
                metadata: {name: data}
                """;
        ComponentReadiness wait = ComponentReadiness.prepare(api.client, "monitor", manifest);
        String deployment = "/apis/apps/v1/namespaces/monitor/deployments/operator";
        for (int updated : List.of(0, 1)) {
            api.get(deployment, Map.of("kind", "Deployment", "apiVersion", "apps/v1",
                    "metadata", Map.of("name", "operator", "generation", 2), "spec", Map.of("replicas", 1),
                    "status", Map.of("observedGeneration", 2, "replicas", 1, "updatedReplicas", updated,
                            "readyReplicas", 1, "availableReplicas", 1)));
            assertThat(wait.await(manifest, Duration.ZERO).output()).contains(updated == 0 ? "operator" : "data");
        }
        api.get("/api/v1/namespaces/monitor/persistentvolumeclaims/data", Map.of("kind", "PersistentVolumeClaim",
                "apiVersion", "v1", "metadata", Map.of("name", "data"), "status", Map.of("phase", "Bound")));
        assertThat(wait.await(manifest, Duration.ZERO).ok()).isTrue();
    }
}

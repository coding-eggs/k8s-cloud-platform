package com.coding.k8sserver.controllers.cluster;

import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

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
                        "ownerReferences", List.of(Map.of("uid", "ds", "controller", true))),
                "spec", Map.of("nodeName", node), "status", Map.of("phase", "Running",
                        "conditions", List.of(Map.of("type", "Ready", "status", ready ? "True" : "False"),
                                Map.of("type", "ContainersReady", "status", "True"))));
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

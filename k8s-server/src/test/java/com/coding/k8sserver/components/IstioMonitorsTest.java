package com.coding.k8sserver.components;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionList;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证组件安装顺序不同情况下监控对象的创建。 */
class IstioMonitorsTest {
    private static final OwnerReference GATEWAY_OWNER =
            new OwnerReferenceBuilder().withApiVersion("apps/v1")
                    .withKind("Deployment").withName("external-gateway").withUid("uid").build();

    /** 分别覆盖先装网格和先装监控的顺序，检查最终的采集配置。 */
    @Test
    void installsTheMonitorAfterEitherComponentAndReusesItOnUpgrade() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ConcurrentHashMap<String, String> stored = new ConcurrentHashMap<String, String>();
        AtomicInteger writes = new AtomicInteger();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String json = null;
            if (path.endsWith("/deployments/external-gateway")) {
                json = """
                        {"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"external-gateway","uid":"gw",
                         "annotations":{"meta.helm.sh/release-name":"external-gateway"}}}
                        """;
            } else if (path.endsWith("/services/istiod") || path.endsWith("/daemonsets/istio-cni-node") || path.endsWith("/daemonsets/ztunnel")) {
                String name = path.substring(path.lastIndexOf('/') + 1);
                boolean service = name.equals("istiod");
                json = """
                        {"apiVersion":"%s","kind":"%s","metadata":{"name":"%s","uid":"uid-%s",
                         "annotations":{"meta.helm.sh/release-name":"%s"}}}
                        """.formatted(service ? "v1" : "apps/v1", service ? "Service" : "DaemonSet", name, name,
                        name.equals("istio-cni-node") ? "istio-cni" : name);
            } else if (path.endsWith("/customresourcedefinitions/podmonitors.monitoring.coreos.com")
                    || path.endsWith("/customresourcedefinitions/servicemonitors.monitoring.coreos.com")) {
                json = "{\"apiVersion\":\"apiextensions.k8s.io/v1\",\"kind\":\"CustomResourceDefinition\"}";
            } else if (path.matches(".*/namespaces/istio-system/(pod|service)monitors") && exchange.getRequestMethod().equals("POST")) {
                json = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                writes.incrementAndGet();
                GenericKubernetesResource resource = Serialization.unmarshal(json,
                        GenericKubernetesResource.class);
                stored.put(path + "/" + resource.getMetadata().getName(), json);
            } else if (exchange.getRequestMethod().equals("GET")) {
                json = stored.get(path);
            }
            int code = json == null ? 404 : 200;
            if (json == null) {
                json = "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"code\":404,\"reason\":\"NotFound\"}";
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(code, body.length);
            try (exchange) { exchange.getResponseBody().write(body); }
        });
        server.start();
        Config config = new ConfigBuilder().withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (KubernetesClient kube = new KubernetesClientBuilder().withConfig(config).build()) {
            IstioMonitors.reconcile(kube, false);
            assertThat(writes.get()).isEqualTo(5);
            assertRule(stored, "servicemonitors/istio-istiod", "uid-istiod", "app", "istiod", "http-monitoring", "/metrics", false);
            assertRule(stored, "podmonitors/istio-cni", "uid-istio-cni-node", "k8s-app", "istio-cni-node", "metrics", "/metrics", false);
            assertRule(stored, "podmonitors/istio-ztunnel", "uid-ztunnel", "app", "ztunnel", "ztunnel-stats", "/metrics", false);
            assertRule(stored, "podmonitors/istio-waypoint", "uid-istiod", "gateway.istio.io/managed", "istio.io-mesh-controller", "metrics", "/stats/prometheus", true);
            assertRule(stored, "podmonitors/istio-external-gateway", "gw", "app.kubernetes.io/instance", "external-gateway", "http-envoy-prom", "/stats/prometheus", false);
            IstioMonitors.reconcile(kube, true);
            assertThat(writes.get()).isEqualTo(5);
            stored.remove("/apis/monitoring.coreos.com/v1/namespaces/istio-system/podmonitors/istio-cni");
            IstioMonitors.reconcile(kube, true);
            assertThat(writes.get()).isEqualTo(6);
            stored.clear();
            IstioMonitors.reconcile(kube, true);
            assertThat(writes.get()).isEqualTo(11);
        } finally {
            server.stop(0);
        }
    }

    private static void assertRule(Map<String, String> stored, String resource, String ownerUid, String label,
                                   String value, String port, String path, boolean allNamespaces) {
        GenericKubernetesResource obj = Serialization.unmarshal(
                stored.get("/apis/monitoring.coreos.com/v1/namespaces/istio-system/" + resource),
                GenericKubernetesResource.class);
        assertThat(obj.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> assertThat(ref.getUid()).isEqualTo(ownerUid));
        boolean service = resource.startsWith("servicemonitors/");
        assertThat(obj.getKind()).isEqualTo(service ? "ServiceMonitor" : "PodMonitor");
        assertThat(obj.getAdditionalProperties().get("spec")).isEqualTo(Map.of(
                "namespaceSelector", allNamespaces ? Map.of("any", true) : Map.of("matchNames", List.of("istio-system")),
                "selector", Map.of("matchLabels", Map.of(label, value)),
                service ? "endpoints" : "podMetricsEndpoints", List.of(Map.of("interval", "30s", "port", port, "path", path))));
    }

    @Test
    void createsOneRuleOwnedByTheGatewayAndReplayingItIsIdempotent() {
        GenericKubernetesResource result = IstioMonitors.desired(IstioMonitors.Rule.INGRESS, null, GATEWAY_OWNER);
        assertThat(result.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> {
            assertThat(ref.getKind()).isEqualTo("Deployment");
            assertThat(ref.getName()).isEqualTo("external-gateway");
            assertThat(ref.getUid()).isEqualTo("uid");
        });
        assertThat(result.getAdditionalProperties().get("spec")).isEqualTo(Map.of(
                "namespaceSelector", Map.of("matchNames", List.of("istio-system")),
                "selector", Map.of("matchLabels", Map.of("app.kubernetes.io/instance", "external-gateway")),
                "podMetricsEndpoints", List.of(Map.of("port", "http-envoy-prom", "path", "/stats/prometheus", "interval", "30s"))));
        assertThat(IstioMonitors.desired(IstioMonitors.Rule.INGRESS, result, GATEWAY_OWNER)).isEqualTo(result);
    }

    @Test
    void adoptsTheLegacyRuleInPlaceAndKeepsScrapeOptionsAndDiscoveryLabels() {
        GenericKubernetesResource old = IstioMonitors.desired(IstioMonitors.Rule.INGRESS, null, GATEWAY_OWNER);
        old.getMetadata().getOwnerReferences().clear();
        old.getMetadata().setLabels(Map.of("release", "ps"));
        old.getMetadata().setResourceVersion("42");
        old.setAdditionalProperty("spec", Map.of(
                "selector", Map.of("matchLabels", Map.of("gateway.networking.k8s.io/gateway-name", "external-gateway")),
                "sampleLimit", 5000,
                "podMetricsEndpoints", List.of(Map.of("port", "metrics", "path", "/stats/prometheus", "interval", "45s"))));
        GenericKubernetesResource result = IstioMonitors.desired(IstioMonitors.Rule.INGRESS, old, GATEWAY_OWNER);
        assertThat(result.getMetadata().getLabels()).containsEntry("release", "ps");
        assertThat(result.getMetadata().getResourceVersion()).isEqualTo("42");
        Map<?, ?> spec = (Map<?, ?>) result.getAdditionalProperties().get("spec");
        assertThat(spec.get("sampleLimit")).isEqualTo(5000);
        assertThat(spec.get("podMetricsEndpoints")).isEqualTo(List.of(Map.of(
                "interval", "45s", "port", "http-envoy-prom", "path", "/stats/prometheus")));
        assertThat(spec.get("selector")).isEqualTo(Map.of("matchLabels", Map.of("app.kubernetes.io/instance", "external-gateway")));
        old.getMetadata().setAnnotations(Map.of("meta.helm.sh/release-name", "custom"));
        assertThatThrownBy(() -> IstioMonitors.desired(IstioMonitors.Rule.INGRESS, old, GATEWAY_OWNER)).hasMessageContaining("其他归属");
    }

    @Test
    void missingCrdDefersTheMonitorUntilPrometheusIsInstalled() {
        KubernetesClient kube = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        NonNamespaceOperation ns = mock(NonNamespaceOperation.class);
        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deployments =
                kube.apps().deployments();
        Mockito.doReturn(ns).when(deployments).inNamespace("istio-system");
        RollableScalableResource named = mock(RollableScalableResource.class);
        Mockito.doReturn(named).when(ns).withName("external-gateway");
        when(named.get())
                .thenReturn(new DeploymentBuilder().withNewMetadata().withUid("uid")
                        .addToAnnotations("meta.helm.sh/release-name", "external-gateway").endMetadata().build());
        NonNamespaceOperation<CustomResourceDefinition,
                CustomResourceDefinitionList, Resource<CustomResourceDefinition>> crds =
                kube.apiextensions().v1().customResourceDefinitions();
        Mockito.doReturn(mock(Resource.class))
                .when(crds).withName(ArgumentMatchers.anyString());
        assertThat(IstioMonitors.reconcile(kube, true)).contains("补建");
        assertThatThrownBy(() -> IstioMonitors.reconcile(kube, false)).hasMessageContaining("缺少 PodMonitor 和 ServiceMonitor CRD");
    }
}

package com.coding.k8sserver.services;

import com.coding.k8score.operations.calico.CalicoPolicyApi;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GpuAdmissionNetworkPolicyTest {
    private static final String CLUSTER = "Business_cluster-A";
    private static final int PORT = 20123;
    private static final Set<String> IPS = Set.of("192.168.85.180", "192.168.85.181", "2001:db8::1");
    private final GpuAdmissionNetworkPolicy policies = new GpuAdmissionNetworkPolicy();

    @Test
    void rulesOnlyAffectTheDedicatedTcpNodePortAndSplitAddressFamilies() {
        var target = Map.of("ports", List.of(PORT));
        var rules = List.of(
                Map.of("action", "Allow", "protocol", "TCP", "destination", target,
                        "source", Map.of("nets", List.of("192.168.85.180/32", "192.168.85.181/32"))),
                Map.of("action", "Allow", "protocol", "TCP", "destination", target,
                        "source", Map.of("nets", List.of("2001:db8::1/128"))),
                Map.of("action", "Deny", "protocol", "TCP", "destination", target));
        assertThat(GpuAdmissionNetworkPolicy.spec(PORT, IPS)).isEqualTo(Map.of(
                "preDNAT", true, "applyOnForward", true, "tier", "default", "order", 0,
                "types", List.of("Ingress"), "ingress", rules,
                "selector", "projectcalico.org/created-by == 'calico-kube-controllers'"));
        assertThat(policies.name(CLUSTER)).startsWith("platform-gpu-admission-")
                .isNotEqualTo(policies.name("business_cluster-a"));
    }

    @Test
    void neverGenerateAnEmptyOrBroadAllowRule() {
        for (String ip : List.of("", "apiserver.local", "0.0.0.0", "::", "::1", "224.0.0.1", "127.0.0.1",
                "192.0.2.0/24", "fe80::1%eth0", "255.255.255.255")) {
            assertThatThrownBy(() -> GpuAdmissionNetworkPolicy.spec(PORT, Set.of(ip, "192.0.2.1")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> GpuAdmissionNetworkPolicy.spec(PORT, Set.of())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GpuAdmissionNetworkPolicy.spec(0, IPS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GpuAdmissionNetworkPolicy.spec(65536, IPS)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policies.name("../other")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(CalicoPolicyApi.class)
    void convergesWithoutDeleteRecreateAndLocksVersionOnChanges(CalicoPolicyApi api) throws Exception {
        try (var k = new Cluster(api)) {
            assertThatThrownBy(() -> policies.verify(k.client, CLUSTER, PORT, IPS)).hasMessageContaining("不存在");
            assertThat(k.writes).isEmpty();
            policies.ensure(k.client, CLUSTER, PORT, IPS);
            var meta = k.saved.getMetadata();
            assertThat(meta.getName()).isEqualTo((api.legacy() ? "default." : "") + policies.name(CLUSTER));
            assertThat(meta.getLabels()).containsEntry("platform.coding/managed-by", "gpu-admission")
                    .containsEntry("projectcalico.org/tier", "default");
            policies.verify(k.client, CLUSTER, PORT, IPS);
            policies.ensure(k.client, CLUSTER, PORT, IPS);
            assertThat(k.writes).containsExactly("POST");
            var replacement = Set.of("192.0.2.5");
            assertThatThrownBy(() -> policies.verify(k.client, CLUSTER, PORT, replacement)).hasMessageContaining("不一致");
            assertThat(k.writes).containsExactly("POST");
            policies.ensure(k.client, CLUSTER, PORT, replacement);
            assertThat(k.writes).containsExactly("POST", "PUT");
            assertThat(k.updateVersion).isEqualTo("1");
            policies.verify(k.client, CLUSTER, PORT, replacement);
            policies.remove(k.client, CLUSTER, PORT);
            assertThat(k.deletion).contains("\"resourceVersion\":\"2\"");
            policies.remove(k.client, CLUSTER, PORT);
            assertThat(k.writes).containsExactly("POST", "PUT", "DELETE");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "no-default", "manual", "partial", "missing", "terminating"})
    void checksEveryNodeAndTheAutomaticWildcardMode(String issue) throws Exception {
        try (var k = new Cluster(CalicoPolicyApi.V3)) {
            k.issue = issue;
            assertThatThrownBy(() -> policies.ensure(k.client, CLUSTER, PORT, IPS))
                    .hasMessageContaining("HostEndpoint");
            assertThat(k.writes).isEmpty();
        }
    }

    @Test
    void acceptsAnEmptyDenySourceButNeverAcceptsANarrowerDeny() throws Exception {
        try (var k = new Cluster(CalicoPolicyApi.V3)) {
            policies.ensure(k.client, CLUSTER, PORT, IPS);
            var spec = new java.util.HashMap<>(GpuAdmissionNetworkPolicy.spec(PORT, IPS));
            var rules = new ArrayList<Object>((List<?>) spec.get("ingress"));
            var deny = new java.util.HashMap<Object, Object>((Map<?, ?>) rules.removeLast());
            deny.put("source", Map.of());
            rules.add(deny);
            spec.put("order", 0.0);
            spec.put("ingress", rules);
            k.saved.setAdditionalProperty("spec", spec);
            policies.verify(k.client, CLUSTER, PORT, IPS);
            deny.put("source", Map.of("nets", List.of("192.0.2.5/32")));
            assertThatThrownBy(() -> policies.verify(k.client, CLUSTER, PORT, IPS)).hasMessageContaining("不一致");
            assertThat(k.writes).containsExactly("POST");
        }
    }

    @Test
    void movingSharedPolicyReplacesTheDestinationInPlaceAndCanRetryAfterACommitFailure() throws Exception {
        try (var k = new Cluster(CalicoPolicyApi.V3)) {
            policies.ensure(k.client, "shared", PORT, IPS);
            assertThatThrownBy(() -> policies.move(k.client, "shared", PORT + 1, PORT + 2, IPS))
                    .hasMessageContaining("端口");
            policies.move(k.client, "shared", PORT, PORT + 1, IPS);
            policies.move(k.client, "shared", PORT, PORT + 1, IPS);
            policies.verify(k.client, "shared", PORT + 1, IPS);
            assertThat(k.writes).containsExactly("POST", "PUT");
            assertThatThrownBy(() -> policies.remove(k.client, "shared", PORT)).hasMessageContaining("端口");
        }
    }

    @Test
    void mismatchedOwnershipOrPortCannotModifyOrReleasePolicy() throws Exception {
        try (var k = new Cluster(CalicoPolicyApi.V3)) {
            policies.ensure(k.client, CLUSTER, PORT, IPS);
            assertThatThrownBy(() -> policies.remove(k.client, CLUSTER, PORT + 1)).hasMessageContaining("端口");
            assertThatThrownBy(() -> policies.ensure(k.client, CLUSTER, PORT + 1, IPS)).hasMessageContaining("端口");
            k.saved.getMetadata().getLabels().clear();
            assertThatThrownBy(() -> policies.remove(k.client, CLUSTER, PORT)).hasMessageContaining("归属");
            assertThatThrownBy(() -> policies.ensure(k.client, CLUSTER, PORT, IPS)).hasMessageContaining("归属");
            assertThat(k.writes).containsExactly("POST");
        }
    }

    @Test
    void checksPersistedRulesBeforeAllowingActivation() throws Exception {
        try (var k = new Cluster(CalicoPolicyApi.V3)) {
            k.issue = "mutated";
            assertThatThrownBy(() -> policies.ensure(k.client, CLUSTER, PORT, IPS)).hasMessageContaining("核验失败");
            assertThat(k.writes).containsExactly("POST");
        }
    }

    /** 只在回环地址模拟必要的 Kubernetes 资源，保留写入后的最新版本以验证真实读回。 */
    private static final class Cluster implements AutoCloseable {
        final HttpServer server;
        final KubernetesClient client;
        final List<String> writes = new CopyOnWriteArrayList<>();
        volatile GenericKubernetesResource saved;
        volatile String issue = "";
        volatile String updateVersion;
        volatile String deletion;
        private final KubernetesSerialization json = new KubernetesSerialization();

        Cluster(CalicoPolicyApi api) throws IOException {
            String version = api.apiVersion();
            String base = "/apis/" + version;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                String method = exchange.getRequestMethod();
                Object response = null;
                if (path.equals(base)) {
                    response = Map.of("kind", "APIResourceList", "apiVersion", "v1", "groupVersion", version,
                            "resources", List.of(Map.of("name", "globalnetworkpolicies", "kind", "GlobalNetworkPolicy"),
                                    Map.of("name", "hostendpoints", "kind", "HostEndpoint")));
                } else if (path.equals("/api/v1/nodes")) {
                    response = Map.of("kind", "NodeList", "apiVersion", "v1", "items", List.of(
                            Map.of("metadata", Map.of("name", "gateway")),
                            Map.of("metadata", Map.of("name", "worker"), "spec", Map.of("unschedulable", true))));
                } else if (path.equals(base + "/kubecontrollersconfigurations/default")) {
                    var mode = Map.of("autoCreate", issue.equals("disabled") ? "Disabled" : "Enabled",
                            "createDefaultHostEndpoint", issue.equals("no-default") ? "Disabled" : "Enabled");
                    response = Map.of("apiVersion", version, "kind", "KubeControllersConfiguration",
                            "metadata", Map.of("name", "default"),
                            "spec", Map.of("controllers", Map.of("node", Map.of("hostEndpoint", mode))));
                } else if (path.equals(base + "/hostendpoints")) {
                    var items = new ArrayList<>();
                    for (String node : List.of("gateway", "worker")) {
                        if (node.equals("worker") && issue.equals("missing")) continue;
                        var meta = new java.util.HashMap<String, Object>();
                        meta.put("name", node + "-auto-hep");
                        if (!issue.equals("manual")) meta.put("labels", Map.of("projectcalico.org/created-by", "calico-kube-controllers"));
                        if (issue.equals("terminating")) meta.put("deletionTimestamp", "2026-01-01T00:00:00Z");
                        items.add(Map.of("kind", "HostEndpoint", "apiVersion", version, "metadata", meta,
                                "spec", Map.of("node", node, "interfaceName", issue.equals("partial") ? "eth0" : "*")));
                    }
                    response = Map.of("apiVersion", version, "kind", "HostEndpointList", "items", items);
                } else if (path.startsWith(base + "/globalnetworkpolicies")) {
                    if (!"GET".equals(method)) writes.add(method);
                    if ("PUT".equals(method) || "POST".equals(method)) {
                        var body = json.unmarshal(exchange.getRequestBody(), GenericKubernetesResource.class);
                        if ("PUT".equals(method)) updateVersion = body.getMetadata().getResourceVersion();
                        body.getMetadata().setResourceVersion(Integer.toString(writes.size()));
                        if (issue.equals("mutated")) body.setAdditionalProperty("spec", Map.of());
                        saved = body;
                    }
                    response = saved;
                    if ("DELETE".equals(method)) {
                        deletion = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                        saved = null;
                    }
                }
                byte[] data = json.asJson(response == null ? Map.of("kind", "Status", "apiVersion", "v1", "code", 404)
                        : response).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(response == null ? 404 : 200, data.length);
                try (var out = exchange.getResponseBody()) { out.write(data); }
            });
            server.start();
            client = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                    .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()).build();
        }

        @Override
        public void close() {
            client.close();
            server.stop(0);
        }
    }
}

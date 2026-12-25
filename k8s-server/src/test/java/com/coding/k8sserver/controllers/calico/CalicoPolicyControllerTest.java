package com.coding.k8sserver.controllers.calico;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.CalicoPolicyResourceDTO;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.calico.CalicoPolicyApi;
import com.coding.k8score.operations.calico.CalicoPolicyOperations;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static com.coding.common.models.k8s.CalicoPolicyKind.GLOBAL_NETWORK_POLICY;
import static com.coding.common.models.k8s.CalicoPolicyKind.HOST_ENDPOINT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证集群访问边界与网络策略资源范围。 */
class CalicoPolicyControllerTest {
    private static final String V3 = "/apis/projectcalico.org/v3";
    private static final String POLICIES = V3 + "/globalnetworkpolicies";
    private static final String ENDPOINTS = V3 + "/hostendpoints";
    private static final Map<String, Object> POLICY = Map.of(
            "selector", "has(edge)", "applyOnForward", true, "preDNAT", true,
            "ingress", List.of(Map.of("action", "Deny", "protocol", "TCP", "destination", Map.of("ports", List.of(8001)))));
    private static final Map<String, Object> ENDPOINT = Map.of("node", "worker", "interfaceName", "eth0",
            "expectedIPs", List.of("10.1.0.1", "fd00::1"), "profiles", List.of("projectcalico-default-allow"));

    private void serve(KubernetesApiFixture api, CalicoPolicyApi version) {
        api.get("/apis/" + version.apiVersion(), Map.of("kind", "APIResourceList", "groupVersion", version.apiVersion(),
                "apiVersion", "v1", "resources", List.of(
                Map.of("name", "globalnetworkpolicies", "kind", "GlobalNetworkPolicy", "namespaced", false),
                Map.of("name", "hostendpoints", "kind", "HostEndpoint", "namespaced", false))));
    }

    private Object live(CalicoPolicyApi api, String kind, String name, Map<String, String> labels, Map<String, Object> spec) {
        return Map.of("apiVersion", api.apiVersion(), "kind", kind, "metadata", Map.of(
                "name", name, "resourceVersion", "31", "uid", "res-id", "labels", labels,
                "annotations", Map.of("ops", "test")), "spec", spec);
    }

    private CalicoPolicyResourceDTO body(String name, Map<String, Object> spec) {
        CalicoPolicyResourceDTO body = new CalicoPolicyResourceDTO();
        body.setName(name);
        body.setSpec(spec);
        return body;
    }

    @Test void clusterBoundaryAndResourcePathsAreNotUserControlled() {
        ResourceAccessResolver resolver = mock(ResourceAccessResolver.class);
        KubernetesOperationsFactory factory = mock(KubernetesOperationsFactory.class);
        CalicoPolicyController controller = new CalicoPolicyController(factory, resolver);
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.get("secrets", "key", "c")).isInstanceOf(CloudPlatformException.class);
        verify(resolver).assertClusterAccess("c");
        verifyNoInteractions(factory);
        assertThatThrownBy(() -> HOST_ENDPOINT.path("../secret")).isInstanceOf(CloudPlatformException.class);
    }

    @ParameterizedTest
    @EnumSource(CalicoPolicyApi.class)
    void createsDefaultTierNamesUsingTheDiscoveredVersion(CalicoPolicyApi version) throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            serve(api, version);
            String name = version.legacy() ? "default.test" : "test";
            String collection = "/apis/" + version.apiVersion() + "/globalnetworkpolicies";
            api.post(collection, live(version, "GlobalNetworkPolicy", name, Map.of(), POLICY));
            CalicoPolicyOperations ops = new CalicoPolicyOperations(api.client, "c", GLOBAL_NETWORK_POLICY);
            assertThat(ops.create(body("test", POLICY)).getName()).isEqualTo(name);
            assertThat(api.posted(collection)).contains("\"name\":\"" + name + "\"", "\"tier\":\"default\"",
                    "\"projectcalico.org/tier\":\"default\"", "\"types\":[\"Ingress\"]", "\"ports\":[8001]");
            assertThat(version.policyName("security.firewall", "security")).isEqualTo("security.firewall");
        }
    }

    @Test void forbiddenDiscoveryDoesNotBypassAuthorizationThroughTheLegacyApi() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            serve(api, CalicoPolicyApi.LEGACY);
            api.forbid(V3);
            assertThatThrownBy(() -> CalicoPolicyApi.resolve(api.client)).isInstanceOf(KubernetesClientException.class);
        }
    }

    @Test void listAndYamlExposeRealMetadataAndPreserveControllerOwnedHostEndpoints() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            serve(api, CalicoPolicyApi.V3);
            Object item = live(CalicoPolicyApi.V3, "HostEndpoint", "worker-auto-hep",
                    Map.of("projectcalico.org/created-by", "calico-kube-controllers"), ENDPOINT);
            String path = ENDPOINTS + "/worker-auto-hep";
            api.get(ENDPOINTS, Map.of("kind", "HostEndpointList", "apiVersion", "projectcalico.org/v3",
                    "items", List.of(item)));
            api.get(path, item);
            CalicoPolicyOperations ops = new CalicoPolicyOperations(api.client, "c", HOST_ENDPOINT);
            assertThat(ops.list(null)).singleElement().satisfies(dto -> {
                assertThat(dto.getClusterId()).isEqualTo("c");
                assertThat(dto.getResourceVersion()).isEqualTo("31");
                assertThat(dto.isManaged()).isTrue();
            });
            assertThat(ops.yaml("worker-auto-hep")).contains("expectedIPs", "projectcalico.org/created-by");
            CalicoPolicyResourceDTO dto = ops.get("worker-auto-hep");
            dto.setLabels(Map.of());
            dto.setManaged(false);
            assertThatThrownBy(() -> ops.update(dto.getName(), dto)).hasMessageContaining("自动管理");
            assertThatThrownBy(() -> ops.delete(dto.getName(), "31")).hasMessageContaining("自动管理");
            assertThat(api.written("PUT", path)).isNull();
            assertThat(api.written("DELETE", path)).isNull();
        }
    }

    @Test void controllerOwnedPolicyIsReadOnly() throws Exception {
        String name = "test-policy";
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            serve(api, CalicoPolicyApi.V3);
            Map<String, String> labels = Map.of("platform.coding/managed-by", "fleet");
            api.get(POLICIES + "/" + name, live(CalicoPolicyApi.V3, "GlobalNetworkPolicy", name, labels, POLICY));
            CalicoPolicyOperations ops = new CalicoPolicyOperations(api.client, "c", GLOBAL_NETWORK_POLICY);
            CalicoPolicyResourceDTO dto = ops.get(name);
            assertThat(dto.isManaged()).isTrue();
            assertThatThrownBy(() -> ops.create(dto)).hasMessageContaining("仅供查看");
            dto.setLabels(Map.of());
            assertThatThrownBy(() -> ops.update(name, dto)).hasMessageContaining("仅供查看");
            assertThatThrownBy(() -> ops.delete(name, "31")).hasMessageContaining("仅供查看");
        }
    }

    @Test void updateAndDeleteUseTheReadResourceVersionEvenWhenTheClientOmitsMetadata() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            serve(api, CalicoPolicyApi.V3);
            String path = ENDPOINTS + "/manual";
            Object original = live(CalicoPolicyApi.V3, "HostEndpoint", "manual", Map.of("edge", "true"), ENDPOINT);
            api.get(path, original);
            api.write("PUT", path, 200, original);
            api.write("DELETE", path, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
            CalicoPolicyOperations ops = new CalicoPolicyOperations(api.client, "c", HOST_ENDPOINT);
            CalicoPolicyResourceDTO dto = body("manual", ENDPOINT);
            assertThatThrownBy(() -> ops.update("manual", dto)).hasMessageContaining("版本");
            assertThatThrownBy(() -> ops.delete("manual", "22")).hasMessageContaining("版本");
            dto.setResourceVersion("31");
            ops.update("manual", dto);
            assertThat(api.written("PUT", path)).contains("\"resourceVersion\":\"31\"", "\"edge\":\"true\"", "\"ops\":\"test\"");
            ops.delete("manual", "31");
            assertThat(api.written("DELETE", path)).contains("\"preconditions\"", "\"resourceVersion\":\"31\"");
        }
    }

    @Test void invalidRulesAndHostBindingsDoNotReachTheServer() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            serve(api, CalicoPolicyApi.V3);
            CalicoPolicyOperations p = new CalicoPolicyOperations(api.client, "c", GLOBAL_NETWORK_POLICY);
            CalicoPolicyOperations h = new CalicoPolicyOperations(api.client, "c", HOST_ENDPOINT);
            assertThatThrownBy(() -> p.create(body("p", Map.of("selector", "all()", "preDNAT", true))))
                    .hasMessageContaining("applyOnForward");
            assertThatThrownBy(() -> p.create(body("p", Map.of("selector", "all()", "preDNAT", true,
                    "applyOnForward", true, "types", List.of("Egress"))))).hasMessageContaining("入站");
            assertThatThrownBy(() -> h.create(body("h", Map.of("node", "master")))).hasMessageContaining("接口");
            assertThatThrownBy(() -> h.create(body("h", Map.of("node", "master", "expectedIPs", List.of("localhost")))))
                    .hasMessageContaining("IPv4");
            assertThat(api.posted(ENDPOINTS)).isNull();
            assertThat(api.posted(POLICIES)).isNull();
        }
    }
}

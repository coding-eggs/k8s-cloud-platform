package com.coding.k8sserver.services;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GpuAdmissionGatewayTest {
    private static final String WEBHOOKS = "/apis/admissionregistration.k8s.io/v1/validatingwebhookconfigurations";
    private static final int PORT = 20453;
    private static final String ID = "cluster-a";
    private static final String PEER = "10.0.0.4";
    private static final String CONTROL = "192.0.2.14";
    private static final String PATH = GpuAdmissionRoute.newBinding();
    private static final String MARKER = ID + "." + GpuAdmissionRoute.newBinding();
    private final GpuQuotaWebhookProperties settings = new GpuQuotaWebhookProperties();
    private final KubernetesClientFactory clients = mock();
    private final K8sClusterMapper clusters = mock();
    private final GpuAdmissionPorts ports = mock();
    private final GpuAdmissionNetworkPolicy policy = mock();
    private final GpuAdmissionRoute routes = mock();
    private final GpuAdmissionRoute.Target target = new GpuAdmissionRoute.Target(AppGatewayHttps.DEFAULTS, 8080);
    private final GpuAdmissionGateway gateway = new GpuAdmissionGateway(clients, clusters, ports, routes, policy, settings);

    private static void endpoints(KubernetesApiFixture api, String namespace, String address) {
        api.get("/apis/discovery.k8s.io/v1/namespaces/" + namespace + "/endpointslices",
                Map.of("apiVersion", "discovery.k8s.io/v1", "kind", "EndpointSliceList", "items", List.of(Map.of(
                        "addressType", "IPv4", "endpoints", List.of(Map.of("conditions", Map.of("ready", true),
                                "addresses", List.of(address)))))));
    }

    private static void nodes(KubernetesApiFixture api, List<?> items) {
        api.get("/api/v1/nodes", Map.of("apiVersion", "v1", "kind", "NodeList", "items", items));
    }

    private static Map<String,Object> node(String role, String internal, String external, String extra) {
        return Map.of("metadata", Map.of("name", "node-" + internal, "labels", Map.of("node-role.kubernetes.io/" + role, ""),
                        "annotations", Map.of(GpuAdmissionGateway.EXTRA_IPS, extra)),
                "status", Map.of("addresses", List.of(Map.of("type", "InternalIP", "address", internal),
                        Map.of("type", "ExternalIP", "address", external), Map.of("type", "Hostname", "address", "host"))));
    }

    private static void hooks(KubernetesApiFixture api, String... urls) {
        var list = java.util.Arrays.stream(urls).map(url -> Map.of("webhooks",
                List.of(Map.of("clientConfig", Map.of("url",url))))).toList();
        api.get(WEBHOOKS, Map.of("apiVersion","admissionregistration.k8s.io/v1",
                "kind","ValidatingWebhookConfigurationList","items",list));
    }

    private GpuAdmissionPorts.Binding setup(KubernetesApiFixture management, KubernetesApiFixture business) {
        var b = new GpuAdmissionPorts.Binding("mgmt", ID, PORT, management.client);
        when(clients.getAdminClient(ID)).thenReturn(business.client);
        when(clusters.selectAllowTenantControlPlaneScheduling(ID)).thenReturn(false);
        when(ports.preview(ID)).thenReturn(b);
        when(ports.find(ID)).thenReturn(b);
        doAnswer(call -> {
            call.<Consumer<GpuAdmissionPorts.Binding>>getArgument(2).accept(b);
            return null;
        }).when(ports).withLock(eq(ID), anyBoolean(), any());
        when(routes.currentBinding(b)).thenReturn(PATH);
        when(routes.target(b)).thenReturn(target);
        when(routes.verify(b, target, PATH)).thenReturn(MARKER);
        management.get("/api/v1/namespaces/istio-system/services/external-gateway", Map.of("kind", "Service",
                "apiVersion", "v1", "metadata", Map.of("name", "external-gateway"), "spec", Map.of("ports", List.of(
                        Map.of("port", PORT, "targetPort", PORT, "nodePort", PORT, "name","pool-"+PORT,"protocol","TCP")))));
        endpoints(management, "istio-system", PEER);
        endpoints(business, "default", CONTROL);
        nodes(business, List.of());
        hooks(business);
        return b;
    }

    @Test void policyIsVerifiedBeforeRouteAndRegistrationAndReusedBySecondNamespace() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var endpoint = new AtomicReference<WebhookClientConfig>();
            gateway.install(ID, cfg -> {
                var inOrder = inOrder(policy, routes);
                inOrder.verify(policy).ensure(mgmt.client, ID, PORT, Set.of(CONTROL));
                inOrder.verify(routes).ensure(b, target, PATH);
                inOrder.verify(routes).verify(b, target, PATH);
                endpoint.set(cfg);
            });
            String url = endpoint.get().getUrl();
            assertThat(url).isEqualTo("https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH);
            assertThat(endpoint.get().getCaBundle()).isNull();
            hooks(business,url);
            when(routes.currentBinding(b)).thenReturn(null);
            gateway.install(ID, cfg -> assertThat(cfg.getUrl()).isEqualTo(url));
            gateway.cleanupIfUnused(ID);
            verify(ports, never()).release(any());
            hooks(business);
            gateway.cleanupIfUnused(ID);
            var order = inOrder(routes, policy, ports);
            order.verify(routes).remove(b);
            order.verify(policy).remove(mgmt.client, ID, PORT);
            order.verify(ports).release(b);
        }
    }

    @Test void whitelistsAllInterfacesOnlyForControlPlanesServingReadyApiEndpoints() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            setup(mgmt, business);
            nodes(business, List.of(
                    node("control-plane", CONTROL, "192.0.2.21", "198.51.100.2, 2001:db8::1, " + CONTROL),
                    node("master", "192.0.2.21", "192.0.2.45", "198.51.100.4"),
                    node("worker", CONTROL, "192.0.2.55", "198.51.100.3")));
            var allowed = Set.of(CONTROL, "192.0.2.21", "198.51.100.2", "2001:db8::1");
            gateway.install(ID, cfg -> {});
            verify(policy).ensure(mgmt.client, ID, PORT, allowed);
            assertThat(gateway.allows(MARKER, PATH, PEER)).isTrue();
            verify(policy).verify(mgmt.client, ID, PORT, allowed);
            nodes(business, List.of(node("master", CONTROL, CONTROL, "198.51.100.8")));
            gateway.install(ID, cfg -> {});
            verify(policy).ensure(mgmt.client, ID, PORT, Set.of(CONTROL, "198.51.100.8"));
            endpoints(business, "default", "192.0.2.30");
            gateway.install(ID, cfg -> {});
            verify(policy).ensure(mgmt.client, ID, PORT, Set.of("192.0.2.30"));
        }
    }

    @Test void extraInterfacesCannotWhitelistAnEntireSubnet() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            setup(mgmt, business);
            nodes(business, List.of(node("master", CONTROL, CONTROL, "192.0.2.0/24")));
            assertThatThrownBy(() -> gateway.install(ID, cfg -> fail("注册过早")))
                    .hasMessageContaining(GpuAdmissionGateway.EXTRA_IPS);
            verifyNoInteractions(policy);
        }
    }

    @Test void refreshOnlyReconcilesAffectedBindingsAndPicksUpNewControlPlaneAddresses() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var row = new com.coding.data.models.system.PlatformIngressPort();
            row.setClusterId(b.management());
            row.setServiceKey(ID);
            when(ports.active()).thenReturn(List.of(row));
            hooks(business,"https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH);
            gateway.reconcile("other");
            verify(ports, never()).withLock(any(),anyBoolean(),any());
            endpoints(business, "default", "192.0.2.15");
            gateway.reconcile(ID);
            verify(policy).ensure(b.client(), ID, PORT, Set.of("192.0.2.15"));
            verify(routes).ensure(b, target, PATH);
            hooks(business);
            gateway.reconcile(b.management());
            verify(ports).release(b);
        }
    }

    @Test void missingPolicyOrTenantControlPlaneSchedulingNeverExposeAListener() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            setup(mgmt,business);
            doThrow(new IllegalStateException("缺少 HostEndpoint")).when(policy).ensure(any(),any(),anyInt(),any());
            assertThatThrownBy(() -> gateway.install(ID, cfg -> fail("注册过早"))).hasMessageContaining("HostEndpoint");
            when(clusters.selectAllowTenantControlPlaneScheduling(ID)).thenReturn(true);
            assertThatThrownBy(() -> gateway.install(ID, cfg -> fail("注册过早"))).hasMessageContaining("控制面");
            verify(routes,never()).ensure(any(),any(),any());
        }
    }

    @Test void callbackRequiresRealGatewayPodBothIdentifiersAndVerifiedPolicy() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            setup(mgmt,business);
            var sources = new GpuQuotaWebhookSources(settings, clients);
            ReflectionTestUtils.setField(sources,"gateway",gateway);
            var http = new MockHttpServletRequest();
            http.addHeader("X-Forwarded-For", CONTROL);
            assertThat(sources.verifiedCluster(PATH, PEER, http)).isNull();
            http.addHeader(GpuAdmissionRoute.HEADER, MARKER);
            assertThat(sources.verifiedCluster(PATH, CONTROL, http)).isNull();
            assertThat(sources.verifiedCluster(GpuAdmissionRoute.newBinding(), PEER, http)).isNull();
            assertThat(sources.verifiedCluster(PATH, PEER, http)).isEqualTo(ID);
            assertThat(gateway.allows(ID + "." + GpuAdmissionRoute.newBinding(), PATH, PEER)).isFalse();
            assertThat(gateway.allows(MARKER, PATH, CONTROL)).isFalse();
            assertThat(gateway.allows(MARKER, GpuAdmissionRoute.newBinding(), PEER)).isFalse();
            http.addHeader(GpuAdmissionRoute.HEADER, MARKER);
            assertThat(sources.verifiedCluster(PATH, PEER, http)).isNull();
            verify(policy).verify(mgmt.client, ID, PORT, Set.of(CONTROL));
            verify(policy,never()).ensure(any(),any(),anyInt(),any());
        }
    }

    @Test void existingEntryWithDriftedPolicyOrAnotherClusterIdentityIsRejected() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            setup(mgmt,business);
            doThrow(new IllegalStateException("策略已变化")).when(policy).verify(any(),any(),anyInt(),any());
            assertThatThrownBy(() -> gateway.allows(MARKER, PATH, PEER)).hasMessageContaining("策略已变化");
            assertThat(gateway.allows("other." + PATH, PATH, PEER)).isFalse();
            verify(routes,never()).ensure(any(),any(),any());
        }
    }

    @Test void exactPostRouteUsesTheProtectedPortAndTheConfiguredTlsSecret() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var real = new GpuAdmissionRoute(settings);
            var listener = real.listener(b, target);
            var rule = real.route(b, target, PATH, MARKER);
            assertThat(listener.toString()).contains("protocol=HTTPS","port="+PORT, "hostname=ackcp.cloud",
                    "mode=Terminate", "name=ackcp-cloud-tls", "from=Same");
            assertThat(rule.toString()).contains("method=POST", "type=Exact", "value=/admission/gpu/"+PATH,
                    "sectionName=platform-gpu-admission-"+PORT, "name=k8s-server", "port=8080",
                    "RequestHeaderModifier", "set=[", MARKER).doesNotContain("PathPrefix");
            String base = "/apis/gateway.networking.k8s.io/v1/namespaces/";
            String name = GpuAdmissionRoute.name(b);
            var meta = Map.of("name",name,"labels", Map.of("platform.coding/managed-by","gpu-admission"),
                    "annotations", Map.of("platform.coding/gpu-cluster",ID));
            mgmt.get(base+"platform-system/httproutes/"+name, Map.of("apiVersion","gateway.networking.k8s.io/v1",
                    "kind","HTTPRoute","metadata",meta,"spec",rule));
            mgmt.get(base+"platform-system/listenersets/"+name, Map.of("apiVersion","gateway.networking.k8s.io/v1",
                    "kind","ListenerSet","metadata",meta,"spec",listener));
            mgmt.get(base+"istio-system/referencegrants/"+name, Map.of("apiVersion","gateway.networking.k8s.io/v1",
                    "kind","ReferenceGrant","metadata",meta,"spec", Map.of(
                    "from",List.of(Map.of("group","gateway.networking.k8s.io","kind","ListenerSet","namespace","platform-system")),
                    "to",List.of(Map.of("group","","kind","Secret","name","ackcp-cloud-tls")))));
            assertThat(real.currentBinding(b)).isEqualTo(PATH);
            assertThat(real.verify(b,target,PATH)).isEqualTo(MARKER);
            assertThatThrownBy(() -> real.verify(b,target,GpuAdmissionRoute.newBinding())).hasMessageContaining("已变化");
        }
    }
}

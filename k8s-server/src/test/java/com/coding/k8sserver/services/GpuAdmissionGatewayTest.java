package com.coding.k8sserver.services;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.system.GpuAdmissionMember;
import com.coding.data.mapper.system.PlatformIngressPortMapper;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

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
        var b = new GpuAdmissionPorts.Binding("mgmt", ID, PORT, management.client, 8L, "platform-system", "app_first", "k8s-server", "cloud-k8s-server");
        when(clients.getAdminClient(ID)).thenReturn(business.client);
        when(clusters.selectAllowTenantControlPlaneScheduling(ID)).thenReturn(false);
        when(ports.preview(ID)).thenReturn(b);
        when(ports.published(b)).thenReturn(b);
        when(ports.find(ID)).thenReturn(b);
        when(ports.binding(any(), eq(ID))).thenReturn(b);
        doAnswer(call -> {
            call.<Runnable>getArgument(1).run();
            return null;
        }).when(ports).withLock(eq(b), any());
        when(ports.withLockedMembers(any(), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        when(ports.policyCurrent(eq(ID),anyLong(),anyInt())).thenReturn(true);
        doAnswer(call -> { call.<Runnable>getArgument(2).run(); return null; }).when(ports).withPolicyLock(any(),anyBoolean(),any());
        var saved = new AtomicReference<>(Set.of(CONTROL));
        doAnswer(call -> { saved.set(call.getArgument(2)); return null; }).when(ports).saveSources(eq(b), anyString(), any(), anyBoolean());
        when(ports.allowed(b, false)).thenAnswer(call -> saved.get());
        when(ports.allowed(b, true)).thenReturn(Set.of());
        when(routes.currentBinding(b)).thenReturn(PATH);
        when(routes.target(b)).thenReturn(target);
        when(routes.verify(b, target, PATH)).thenReturn(MARKER);
        gatewayPort(management, PORT);
        endpoints(management, "istio-system", PEER);
        endpoints(business, "default", CONTROL);
        nodes(business, List.of());
        hooks(business);
        return b;
    }

    private static void gatewayPort(KubernetesApiFixture management, int port) {
        management.get("/api/v1/namespaces/istio-system/services/external-gateway", Map.of("kind", "Service",
                "apiVersion", "v1", "metadata", Map.of("name", "external-gateway"), "spec", Map.of("ports", List.of(
                        Map.of("port", port, "targetPort", port, "nodePort", port, "name","pool-"+port,"protocol","TCP")))));
    }

    private GpuAdmissionMember member(GpuAdmissionPorts.Binding initial) {
        var row = new GpuAdmissionMember();
        row.setManagementId(initial.management());
        row.setTargetId(ID);
        row.setSourceIps(CONTROL);
        row.setSyncState("ACTIVE");
        when(ports.active()).thenReturn(List.of(row));
        var current = new AtomicReference<>(initial);
        when(ports.binding(row, ID)).thenAnswer(call -> current.get());
        doAnswer(call -> {
            current.set(call.getArgument(1));
            row.setSyncState(call.getArgument(2));
            return null;
        }).when(ports).transition(any(), any(), any());
        doAnswer(call -> { row.setSyncState("PENDING"); return null; }).when(ports).beginRepair(any(),anyString());
        doAnswer(call -> { row.setSyncState("ACTIVE"); return null; }).when(ports).complete(any());
        return row;
    }

    @Test void doesNotRemoveThePolicyIfTheOriginalPortRecoversBeforeTheLockIsAcquired() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt, business);
            var row = member(b);
            when(ports.published(b)).thenReturn(null, b);
            assertThatThrownBy(() -> gateway.reconcile()).hasMessageContaining("已恢复");
            verifyNoInteractions(policy, routes);
            assertThat(row.getSyncState()).isEqualTo("ACTIVE");
        }
    }

    @Test void suspendsOnlyOnceWhenHttpsIsReleasedAndResumesOnTheOriginalPort() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture();
             var registration = mockStatic(GpuQuotaWebhookRegistration.class)) {
            var b = setup(mgmt, business);
            var row = member(b);
            String url = "https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH;
            hooks(business, url);
            when(ports.published(b)).thenReturn(null);
            gateway.reconcile();
            gateway.reconcile();
            assertThat(row.getSyncState()).isEqualTo("MISSING");
            verify(routes).remove(b);
            verify(policy).remove(mgmt.client, "shared", PORT);
            verify(ports, never()).forget(any());
            registration.verifyNoInteractions();

            when(ports.published(b)).thenReturn(b);
            when(routes.currentBinding(b)).thenReturn(null);
            gateway.reconcile();
            verify(policy).move(mgmt.client, "shared", PORT, PORT, Set.of(CONTROL));
            verify(routes).ensure(b, target, PATH);
            registration.verify(() -> GpuQuotaWebhookRegistration.moveEndpoint(eq(business.client), any(),
                    argThat(c -> url.equals(c.getUrl()))));
            assertThat(row.getSyncState()).isEqualTo("ACTIVE");
        }
    }

    @Test void movesSharedPolicyAndRouteEvenWhileOfflineThenRetriesFailedNamespaceProbes() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture();
             var registration = mockStatic(GpuQuotaWebhookRegistration.class)) {
            var b = setup(mgmt, business);
            var row = member(b);
            int port = PORT + 1;
            var next = new GpuAdmissionPorts.Binding(b.management(), ID, port, mgmt.client, 10L,
                    b.namespace(), b.appId(), b.key(), b.service());
            gatewayPort(mgmt, port);
            when(ports.published(b)).thenReturn(next);
            when(ports.published(next)).thenReturn(next);
            when(ports.allowed(next, false)).thenReturn(Set.of(CONTROL));
            doAnswer(call -> { call.<Runnable>getArgument(1).run(); return null; }).when(ports).withLock(eq(next), any());
            when(routes.target(next)).thenReturn(target);
            when(routes.currentBinding(next)).thenReturn(PATH);
            business.forbid(WEBHOOKS);
            gateway.reconcile();
            var order = inOrder(policy, routes);
            order.verify(policy).move(mgmt.client, "shared", PORT, port, Set.of(CONTROL));
            order.verify(routes).ensure(next, target, PATH);
            registration.verifyNoInteractions();
            assertThat(row.getSyncState()).isEqualTo("PENDING");

            String oldUrl = "https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH;
            String newUrl = "https://ackcp.cloud:" + port + "/admission/gpu/" + PATH;
            hooks(business, oldUrl, newUrl);
            registration.when(() -> GpuQuotaWebhookRegistration.moveEndpoint(any(), any(), any()))
                    .thenThrow(new IllegalStateException("probe failed")).thenAnswer(call -> null);
            gateway.reconcile();
            assertThat(row.getSyncState()).isEqualTo("PENDING");
            gateway.reconcile();
            assertThat(row.getSyncState()).isEqualTo("ACTIVE");
            hooks(business, newUrl, newUrl);
            gateway.reconcile();
            registration.verify(() -> GpuQuotaWebhookRegistration.moveEndpoint(eq(business.client), any(),
                    argThat(c -> newUrl.equals(c.getUrl()))), times(4));
            verify(ports).complete(next);
            verify(policy).move(mgmt.client, "shared", PORT, port, Set.of(CONTROL));
        }
    }

    @Test void policyIsVerifiedBeforeRouteAndRegistrationAndReusedBySecondNamespace() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var endpoint = new AtomicReference<WebhookClientConfig>();
            gateway.install(ID, cfg -> {
                var inOrder = inOrder(policy, routes);
                inOrder.verify(policy).ensure(mgmt.client, "shared", PORT, Set.of(CONTROL));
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
            verify(ports, never()).forget(any());
            hooks(business);
            gateway.cleanupIfUnused(ID);
            var order = inOrder(routes, policy, ports);
            order.verify(routes).remove(b);
            order.verify(policy).remove(mgmt.client, "shared", PORT);
            order.verify(ports).forget(b);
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
            verify(policy).ensure(mgmt.client, "shared", PORT, allowed);
            assertThat(gateway.allows(MARKER, PATH, PEER)).isTrue();
            verify(policy,never()).verify(any(),any(),anyInt(),any());
            nodes(business, List.of(node("master", CONTROL, CONTROL, "198.51.100.8")));
            gateway.install(ID, cfg -> {});
            verify(policy).ensure(mgmt.client, "shared", PORT, Set.of(CONTROL, "198.51.100.8"));
            endpoints(business, "default", "192.0.2.30");
            gateway.install(ID, cfg -> {});
            verify(policy).ensure(mgmt.client, "shared", PORT, Set.of("192.0.2.30"));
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

    @Test void scheduledReconciliationPicksUpNewControlPlaneAddressesAndCleansUpUnusedMembers() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var row = new GpuAdmissionMember();
            row.setManagementId(b.management());
            row.setTargetId(ID);
            row.setSourceIps(CONTROL);
            when(ports.active()).thenReturn(List.of(row));
            hooks(business,"https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH);
            endpoints(business, "default", "192.0.2.15");
            gateway.reconcile();
            verify(policy).ensure(b.client(), "shared", PORT, Set.of("192.0.2.15"));
            verify(routes).ensure(b, target, PATH);
            hooks(business);
            gateway.reconcile();
            verify(ports).forget(b);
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
            verify(ports).policyCurrent(ID,8L,PORT);
            verify(policy,never()).ensure(any(),any(),anyInt(),any());
        }
    }

    @Test void existingEntryWithDriftedPolicyOrAnotherClusterIdentityIsRejected() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            setup(mgmt,business);
            assertThat(gateway.allows(MARKER, PATH, PEER)).isTrue();
            when(ports.policyCurrent(eq(ID),anyLong(),anyInt())).thenReturn(false);
            assertThat(gateway.allows(MARKER, PATH, PEER)).isFalse();
            assertThat(gateway.allows("other." + PATH, PATH, PEER)).isFalse();
            verify(routes,never()).ensure(any(),any(),any());
        }
    }

    @Test void twoClustersShareOneApplicationPortAndAnOutageDoesNotRemoveTheOtherSource() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var east = new KubernetesApiFixture();
             var west = new KubernetesApiFixture()) {
            var b = setup(mgmt, east);
            when(clients.getAdminClient("mgmt")).thenReturn(mgmt.client);
            when(clients.getAdminClient("west")).thenReturn(west.client);
            when(clusters.lockAdmissionClusters(eq("mgmt"),anyString())).thenReturn(List.of("mgmt",ID,"west"));
            when(clusters.activeManagementId()).thenReturn("mgmt");
            endpoints(west, "default", "192.0.2.44");
            nodes(west,List.of());
            hooks(west);
            var app = new PlatformIngressPort();
            app.setId(b.id());
            app.setNamespace(b.namespace());
            app.setServiceKey(b.key());
            app.setAppId(b.appId());
            app.setStatus("ACTIVE");
            app.setOwnerKind("APP");
            app.setClusterId("mgmt");
            app.setProtocol("HTTPS");
            app.setPort(PORT);
            var published = new GpuAdmissionMember();
            published.setManagementId("mgmt");
            published.setIngressId(b.id());
            published.setNamespace(b.namespace());
            published.setServiceKey(b.key());
            published.setAppId(b.appId());
            published.setBackendService(b.service());
            published.setPort(PORT);
            var mapper = mock(PlatformIngressPortMapper.class);
            when(mapper.lockGpuIngress(b.id())).thenReturn(app);
            when(mapper.gpuIngressCandidates("mgmt", b.namespace(), b.key())).thenReturn(List.of(published));
            var members = new HashMap<String,GpuAdmissionMember>();
            when(mapper.activeGpuAdmissions()).thenAnswer(call -> List.copyOf(members.values()));
            when(mapper.insertGpuMember(anyString(),eq(b.id()),anyString())).thenAnswer(call -> {
                var member = new GpuAdmissionMember();
                org.springframework.beans.BeanUtils.copyProperties(published,member);
                member.setTargetId(call.getArgument(0));
                member.setSourceIps(call.getArgument(2));
                members.put(member.getTargetId(),member);
                return 1;
            });
            when(mapper.deleteGpuMember(anyString(),eq(b.id()))).thenAnswer(call ->
                    members.remove(call.<String>getArgument(0)) == null ? 0 : 1);
            var tx = mock(PlatformTransactionManager.class);
            when(tx.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
            when(mapper.claimGpuSync(anyString(),anyString())).thenReturn(1);
            when(mapper.gpuPolicyCurrent(anyString(),anyLong(),anyInt(),anyInt())).thenReturn(true);
            var shared = new GpuAdmissionPorts(clusters, mapper, clients, settings, tx);
            when(routes.target(any())).thenReturn(target);
            var system = new GpuAdmissionGateway(clients,clusters,shared,routes,policy,settings);
            var urls = new HashMap<String,String>();
            system.install(ID, cfg -> urls.put(ID,cfg.getUrl()));
            hooks(east, urls.get(ID));
            east.forbid("/apis/discovery.k8s.io/v1/namespaces/default/endpointslices");
            system.install("west", cfg -> urls.put("west",cfg.getUrl()));
            hooks(west,urls.get("west"));
            assertThat(urls.values()).allMatch(url -> url.startsWith("https://ackcp.cloud:" + PORT + "/admission/gpu/gw-"));
            assertThat(urls.get("west")).isNotEqualTo(urls.get(ID));
            verify(policy).ensure(mgmt.client, "shared", PORT, Set.of(CONTROL,"192.0.2.44"));
            system.reconcile();
            assertThat(members).hasSize(2);
            hooks(east);
            system.cleanupIfUnused(ID);
            verify(policy).ensure(mgmt.client, "shared", PORT, Set.of("192.0.2.44"));
            assertThat(members).containsOnlyKeys("west");
            hooks(west);
            system.cleanupIfUnused("west");
            verify(policy).remove(mgmt.client, "shared", PORT);
            assertThat(members).isEmpty();
            verify(mapper,never()).releaseService(any(),any(),any());
        }
    }

    @Test void disablingOneClusterPreservesOtherSourcesAndTheSharedPolicy() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt, business);
            when(ports.allowed(b, true)).thenReturn(Set.of("192.0.2.38"));
            gateway.cleanupIfUnused(ID);
            verify(routes).remove(b);
            verify(policy).ensure(mgmt.client, "shared", PORT, Set.of("192.0.2.38"));
            verify(policy, never()).remove(any(), any(), anyInt());
            verify(ports).forget(b);
        }
    }

    @Test void exactPostRoutesUseSameApplicationListenerAndIndependentMarkers() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var second = new GpuAdmissionPorts.Binding("mgmt", "west", PORT, mgmt.client, 8L,
                    b.namespace(), b.appId(), b.key(), b.service());
            var real = new GpuAdmissionRoute(settings);
            var rule = real.route(b, target, PATH, MARKER);
            var west = real.route(second, target, GpuAdmissionRoute.newBinding(), "west." + GpuAdmissionRoute.newBinding());
            assertThat(rule.get("parentRefs")).isEqualTo(west.get("parentRefs"));
            assertThat(rule.get("rules")).isNotEqualTo(west.get("rules"));
            assertThat(rule.toString()).contains("method=POST", "type=Exact", "value=/admission/gpu/"+PATH,
                    "sectionName=p"+PORT+"-https", "name=platform-ingress", "name=cloud-k8s-server", "port=8080",
                    "RequestHeaderModifier", "set=[", MARKER).doesNotContain("PathPrefix");
            String base = "/apis/gateway.networking.k8s.io/v1/namespaces/";
            String name = GpuAdmissionRoute.name(b);
            assertThat(name).isNotEqualTo(GpuAdmissionRoute.name(second));
            var meta = Map.of("name",name,"labels", Map.of("platform.coding/managed-by","gpu-admission"),
                    "annotations", Map.of("platform.coding/gpu-cluster",ID));
            mgmt.get(base+"platform-system/httproutes/"+name, Map.of("apiVersion","gateway.networking.k8s.io/v1",
                    "kind","HTTPRoute","metadata",meta,"spec",rule));
            assertThat(real.currentBinding(b)).isEqualTo(PATH);
            assertThat(real.verify(b,target,PATH)).isEqualTo(MARKER);
            assertThatThrownBy(() -> real.verify(b,target,GpuAdmissionRoute.newBinding())).hasMessageContaining("已变化");
        }
    }

    @Test void syncsLatestPortAfterReconnect() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture();
             var registration = mockStatic(GpuQuotaWebhookRegistration.class)) {
            var b = setup(mgmt, business);
            member(b);
            // Another replica finished moving the shared listener, but this webhook still has the original port.
            hooks(business,"https://ackcp.cloud:" + (PORT - 2) + "/admission/gpu/" + PATH);
            gateway.reconcile();
            registration.verify(() -> GpuQuotaWebhookRegistration.moveEndpoint(eq(business.client), any(),
                    argThat(cfg -> cfg.getUrl().equals("https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH))));
        }
    }

    @Test void reportsAllClustersAgainstPublishedIngress() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var row = member(b);
            var service = new GpuAdmissionOverview(ports,routes,gateway,mock(),clients,settings);
            assertThat(service.entry().port()).isEqualTo(PORT);
            assertThat(service.inspect(ID).hooks()).singleElement().satisfies(h -> assertThat(h.state()).isEqualTo("MISSING"));
            var config = settings.gatewayConfig("ackcp.cloud", PORT - 2, PATH);
            var hook = GpuQuotaWebhookRegistration.desired("movie","uid1",config);
            hook.getMetadata().setUid("config-uid");
            var actual = GpuAdmissionOverview.describe(hook,true,true);
            assertThat(actual.namespace()).isEqualTo("movie");
            assertThat(actual.uid()).isEqualTo("config-uid");
            assertThat(actual.port()).isEqualTo(PORT - 2);
            assertThat(actual.toString()).doesNotContain(PATH);
            hook.getWebhooks().getFirst().setFailurePolicy("Ignore");
            assertThat(GpuAdmissionOverview.describe(hook,true,true).state()).isEqualTo("INVALID");
            business.forbid(WEBHOOKS);
            assertThat(service.inspect(ID).error()).isNotBlank();
            when(ports.published(b)).thenReturn(null);
            assertThat(service.entry().port()).isNull();
            verify(ports,never()).saveSources(any(),anyString(),any(),anyBoolean());
        }
    }

    @Test void manualSyncReleasesLeaseOnFailureAndReadsLatestPort() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture();
             var registration = mockStatic(GpuQuotaWebhookRegistration.class)) {
            var b = setup(mgmt,business);
            member(b);
            business.forbid(WEBHOOKS);
            assertThatThrownBy(() -> gateway.sync(ID)).isInstanceOf(RuntimeException.class);
            verify(ports).releaseSync(eq(ID),anyString());
            hooks(business,"https://ackcp.cloud:" + (PORT-1) + "/admission/gpu/" + PATH);
            assertThat(gateway.sync(ID).verified()).hasSize(1);
            registration.verify(() -> GpuQuotaWebhookRegistration.moveEndpoint(eq(business.client),any(),any()));
            verify(ports,times(2)).releaseSync(eq(ID),anyString());
        }
    }
    @Test void callbackUsesFreshPolicyCheckWithoutCalicoReads() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            setup(mgmt, business);
            assertThat(gateway.allows(MARKER, PATH, PEER)).isTrue();
            verifyNoInteractions(policy);
            verify(ports, never()).allowed(any(),anyBoolean());
        }
    }
    @Test void failedAdditionPreservesConfirmedMembers() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            member(b);
            hooks(business,"https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH);
            nodes(business,List.of(node("master",CONTROL,"192.0.2.15","")));
            doThrow(new IllegalStateException("Calico unavailable")).when(policy).ensure(any(),any(),anyInt(),any());
            gateway.reconcile();
            verify(policy).verify(mgmt.client,"shared",PORT,Set.of(CONTROL));
            verify(ports).markPolicy(b,true);
            assertThat(ports.allowed(b,false)).containsExactly(CONTROL);
        }
    }

    @Test void retriesProbeIfPortWasSavedBeforeTheFailure() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture();
             var registration = mockStatic(GpuQuotaWebhookRegistration.class)) {
            var b = setup(mgmt,business);
            var row = member(b);
            hooks(business,"https://ackcp.cloud:" + (PORT-1) + "/admission/gpu/" + PATH);
            registration.when(() -> GpuQuotaWebhookRegistration.moveEndpoint(any(),any(),any()))
                    .thenThrow(new IllegalStateException("probe failed")).thenAnswer(call -> null);
            assertThat(gateway.sync(ID).failed()).hasSize(1);
            assertThat(row.getSyncState()).isEqualTo("PENDING");
            hooks(business,"https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH);
            gateway.reconcile();
            registration.verify(() -> GpuQuotaWebhookRegistration.moveEndpoint(any(),any(),any()),times(2));
            assertThat(row.getSyncState()).isEqualTo("ACTIVE");
        }
    }

    @Test void slowDiscoveryCannotRestoreRemovedAddress() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            var row = member(b);
            hooks(business,"https://ackcp.cloud:" + PORT + "/admission/gpu/" + PATH);
            doAnswer(call -> {
                // 第二副本先完成更新，前一轮拿到的 IP 已经过期。
                row.setSourceIps("192.0.2.99");
                call.<Runnable>getArgument(2).run();
                return null;
            }).when(ports).withPolicyLock(any(),anyBoolean(),any());
            gateway.reconcile();
            verify(policy).ensure(mgmt.client, "shared", PORT, Set.of("192.0.2.99"));
            verify(ports,never()).saveSources(any(),any(),any(),anyBoolean());
        }
    }

    @Test void policyOnlyCheckpointDuringSlowSync() throws Exception {
        try (var mgmt = new KubernetesApiFixture(); var business = new KubernetesApiFixture()) {
            var b = setup(mgmt,business);
            member(b);
            ReflectionTestUtils.setField(gateway,"lastPolicyCheck",System.nanoTime()-java.util.concurrent.TimeUnit.MINUTES.toNanos(2));
            gateway.policyCheckpoint();
            gateway.policyCheckpoint();
            verify(policy).verify(mgmt.client,"shared",PORT,Set.of(CONTROL));
            verify(ports).markPolicy(b,true);
            verifyNoInteractions(routes);
        }
    }
}

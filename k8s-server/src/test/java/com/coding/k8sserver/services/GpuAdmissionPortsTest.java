package com.coding.k8sserver.services;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.system.GpuAdmissionMember;
import com.coding.data.mapper.system.PlatformIngressPortMapper;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class GpuAdmissionPortsTest {
    private static final String MANAGEMENT = "mgmt";
    private static final String CLUSTER = "worker-a";
    private static final String APP = "app_a";
    private static final String SERVICE = "/api/v1/namespaces/istio-system/services/external-gateway";
    private final PlatformIngressPortMapper rows = mock(PlatformIngressPortMapper.class);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
    private KubernetesApiFixture api;
    private GpuAdmissionPorts ports;

    @BeforeEach
    void setup() throws Exception {
        api = new KubernetesApiFixture();
        var clients = mock(KubernetesClientFactory.class);
        when(clients.getAdminClient(MANAGEMENT)).thenReturn(api.client);
        var clusters = mock(K8sClusterMapper.class);
        when(clusters.activeManagementId()).thenReturn(MANAGEMENT);
        when(transactions.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition tx = call.getArgument(0);
            assertThat(tx.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return new SimpleTransactionStatus();
        });
        ports = new GpuAdmissionPorts(clusters, rows, clients, new GpuQuotaWebhookProperties(), transactions);
        api.get(SERVICE, service(port(20000), port(20001), port(20002), port(20003)));
    }

    @AfterEach
    void close() { api.close(); }

    private static ServicePort port(int number) {
        return new ServicePortBuilder().withName("pool-" + number).withPort(number).withNodePort(number)
                .withProtocol("TCP").withTargetPort(new IntOrString(number)).build();
    }

    private static Service service(ServicePort... ports) {
        return new ServiceBuilder().withNewMetadata().withName("external-gateway").withNamespace("istio-system")
                .endMetadata().withNewSpec().withType("NodePort").withPorts(ports).endSpec().build();
    }

    private static PlatformIngressPort held(int port) {
        var row = new PlatformIngressPort();
        row.setId((long) port);
        row.setPort(port);
        row.setClusterId(MANAGEMENT);
        row.setNamespace("platform-system");
        row.setOwnerKind("APP");
        row.setAppId(APP);
        row.setServiceKey("k8s-server");
        row.setProtocol("HTTPS");
        row.setStatus("ACTIVE");
        return row;
    }

    @Test
    void onlyPoolNamedTcpPortsWithMatchingServiceTargetAndNodePortAreEligible() {
        var service = service(port(20000),
                new ServicePortBuilder(port(20001)).withNodePort(31001).build(),
                new ServicePortBuilder(port(20002)).withTargetPort(new IntOrString(8080)).build(),
                new ServicePortBuilder(port(20003)).withProtocol("UDP").build(),
                new ServicePortBuilder(port(20004)).withName("harbor").build(),
                new ServicePortBuilder(port(20005)).withTargetPort(new IntOrString("https")).build(),
                new ServicePortBuilder(port(20006)).withNodePort(null).build());
        assertThat(GpuAdmissionPorts.declared(service)).containsExactly(20000);
        service.getMetadata().setDeletionTimestamp("2026-01-01T00:00:00Z");
        assertThat(GpuAdmissionPorts.declared(service)).isEmpty();
        assertThat(GpuAdmissionPorts.declared(null)).isEmpty();
    }

    private static GpuAdmissionMember member(String name, String sources) {
        var row = new GpuAdmissionMember();
        row.setAppId(APP);
        row.setManagementId(MANAGEMENT);
        row.setTargetId(name);
        row.setIngressId(20001L);
        row.setPort(20001);
        row.setNamespace("platform-system");
        row.setSourceIps(sources);
        row.setBackendService("cloud-k8s-server");
        row.setServiceKey("k8s-server");
        return row;
    }

    private GpuAdmissionPorts.Binding published() {
        when(rows.gpuIngressCandidates(MANAGEMENT, "platform-system", "k8s-server"))
                .thenReturn(List.of(member(null, null)));
        when(rows.lockGpuIngress(20001L)).thenReturn(held(20001));
        return ports.preview(CLUSTER);
    }

    @Test void requiresExactlyOnePublishedServiceAndNeverAllocatesAnUnusedPort() {
        assertThatThrownBy(() -> ports.preview(CLUSTER)).hasMessageContaining("网关 HTTPS");
        var b = published();
        assertThat(b.port()).isEqualTo(20001);
        assertThat(b.service()).isEqualTo("cloud-k8s-server");
        when(rows.gpuIngressCandidates(any(),any(),any())).thenReturn(List.of(member(null,null), member(null,null)));
        assertThatThrownBy(() -> ports.preview(CLUSTER)).hasMessageContaining("多个");
        verify(rows, never()).insert(any());
        verify(rows, never()).reactivate(any());
    }

    @Test void membershipChangesUseApplicationRowLockAndNeverReleaseOrMutateTheAppPort() {
        var b = published();
        when(rows.insertGpuMember(eq(CLUSTER), eq(b.id()), anyString())).thenReturn(1);
        ports.withPolicyLock(b, false, () -> ports.saveSources(b, CLUSTER, Set.of("192.0.2.15","192.0.2.14"), true));
        verify(rows).insertGpuMember(CLUSTER, 20001L, "192.0.2.14,192.0.2.15");
        when(rows.activeGpuAdmissions()).thenReturn(List.of(member(CLUSTER, "192.0.2.14,192.0.2.15")));
        when(rows.updateGpuSources(eq(CLUSTER),eq(b.id()),anyString())).thenReturn(1);
        ports.withPolicyLock(b, false, () -> ports.saveSources(b, CLUSTER, Set.of("192.0.2.22"), false));
        verify(rows).updateGpuSources(CLUSTER, 20001L, "192.0.2.22");
        when(rows.deleteGpuMember(CLUSTER, 20001L)).thenReturn(1);
        ports.withLock(b, () -> ports.forget(b));
        verify(rows, times(2)).lockGpuIngress(20001L);
        verify(rows, times(3)).lockGpuMembers();
        verify(rows, never()).releaseService(any(),any(),any());
        verify(rows, never()).updateProtocol(any());
        verify(rows).deleteGpuMember(CLUSTER, 20001L);
    }

    @Test void rediscoversOnlyTheOriginalServiceEvenIfTheOldPortOrServiceKeyWasReused() {
        var previous = published();
        var next = member(null, null);
        next.setIngressId(999L);
        next.setPort(20003);
        var other = member(null, null);
        other.setAppId("another");
        when(rows.gpuIngressCandidates(MANAGEMENT, "platform-system", "k8s-server"))
                .thenReturn(List.of(other)).thenReturn(List.of(other, next));
        assertThat(ports.published(previous)).isNull();
        assertThat(ports.published(previous).port()).isEqualTo(20003);
    }

    @Test void invalidSourceDoesNotPoisonTheSharedSnapshot() {
        var b = published();
        assertThatThrownBy(() -> ports.withPolicyLock(b, false, () -> ports.saveSources(b, CLUSTER, Set.of("127.0.0.1"), true)))
                .isInstanceOf(IllegalArgumentException.class);
        verify(rows, never()).insertGpuMember(any(), anyLong(), any());
        verify(rows, never()).updateGpuSources(any(), anyLong(), any());
    }

    @Test void combinesSnapshotsAndRetainsAddressesStillUsedByOtherClusters() {
        var b = published();
        when(rows.activeGpuAdmissions()).thenReturn(List.of(member(CLUSTER, "192.0.2.14,192.0.2.15"),
                member("worker-b","192.0.2.15,2001:db8::1")));
        assertThat(ports.allowed(b, false)).containsExactlyInAnyOrder("192.0.2.14","192.0.2.15","2001:db8::1");
        assertThat(ports.allowed(b, true)).containsExactlyInAnyOrder("192.0.2.15","2001:db8::1");
        assertThat(ports.find("worker-b").port()).isEqualTo(b.port());
    }

    @ParameterizedTest
    @ValueSource(strings = {"released", "other", "draft", "http", "foreign"})
    void refusesARepurposedPortBeforeWriting(String change) {
        var b = published();
        var row = held(b.port());
        switch (change) {
            case "released" -> row.setStatus("RELEASED");
            case "other" -> row.setAppId("other");
            case "draft" -> row.setProtocol("HTTPS_R");
            case "http" -> row.setProtocol("HTTP");
            case "foreign" -> row.setOwnerKind("MIDDLEWARE");
        }
        when(rows.lockGpuIngress(b.id())).thenReturn(row);
        assertThatThrownBy(() -> ports.withPolicyLock(b, false, () -> ports.saveSources(b, CLUSTER, Set.of("192.0.2.31"), true))).hasMessageContaining("已变化");
        verify(rows, never()).insertGpuMember(any(),anyLong(),any());
    }

    @Test void liveApplicationRouteAndListenerMustAgreeWithTheAllocatedPortAndBackend() {
        var b = published();
        var tls = AppGatewayHttps.DEFAULTS;
        var labels = Map.of("platform.coding/app", APP, "platform.coding/app-node", b.key());
        var listener = new GenericKubernetesResource();
        listener.setMetadata(new ObjectMetaBuilder().withName("platform-ingress").build());
        listener.setAdditionalProperty("spec", Map.of(
                "parentRef",Map.of("namespace","istio-system","name","external-gateway"),
                "listeners",List.of(Map.of("name","p20001-https","port",20001,"protocol","HTTPS",
                        "hostname",tls.hostname(),"tls",Map.of("mode","Terminate","certificateRefs",
                        List.of(Map.of("namespace","istio-system","name",tls.secretName())))))));
        var route = new GenericKubernetesResource();
        route.setMetadata(new ObjectMetaBuilder().withName(b.service()).withLabels(labels).build());
        var parent = Map.of("name","platform-ingress","kind","ListenerSet","sectionName","p20001-https");
        var backend = Map.of("name",b.service(),"port",8080);
        route.setAdditionalProperty("spec",Map.of("parentRefs",List.of(parent),
                "rules",List.of(Map.of("backendRefs",List.of(backend)))));
        assertThat(GpuAdmissionRoute.publishedBackend(b,tls,listener,route)).isEqualTo(8080);
        assertThatThrownBy(() -> GpuAdmissionRoute.publishedBackend(b,tls,null,route)).hasMessageContaining("监听");
        assertThatThrownBy(() -> GpuAdmissionRoute.publishedBackend(b,tls,listener,null)).hasMessageContaining("路由");
        route.setAdditionalProperty("spec",Map.of("parentRefs",List.of(parent),"rules",List.of(Map.of(
                "backendRefs",List.of(backend),"matches",List.of(Map.of("path",Map.of(
                        "type","PathPrefix","value","/private")))))));
        assertThatThrownBy(() -> GpuAdmissionRoute.publishedBackend(b,tls,listener,route)).hasMessageContaining("路径");
        route.setAdditionalProperty("spec",Map.of("parentRefs",List.of(parent),
                "rules",List.of(Map.of("backendRefs",List.of(Map.of("name","other","port",8080))))));
        assertThatThrownBy(() -> GpuAdmissionRoute.publishedBackend(b,tls,listener,route)).hasMessageContaining("路由");
    }

    @Test void disableWinningBeforeFirstRegistrationStopsPolicyWrite() {
        var b = published();
        assertThatThrownBy(() -> ports.withPolicyLock(b,true, () -> org.junit.jupiter.api.Assertions.fail()))
                .hasMessageContaining("集群已停用");
        verify(rows,never()).insertGpuMember(any(),anyLong(),any());
    }
}

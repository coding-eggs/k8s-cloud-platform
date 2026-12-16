package com.coding.k8sserver.services;

import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformIngressPortMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class GpuAdmissionPortsTest {
    private static final String MANAGEMENT = "mgmt";
    private static final String CLUSTER = "worker-a";
    private static final String APP = "gpu-admission";
    private static final String SERVICE = "/api/v1/namespaces/istio-system/services/external-gateway";
    private final PlatformIngressPortMapper rows = mock(PlatformIngressPortMapper.class);
    private final PlatformComponentOperationMapper components = mock(PlatformComponentOperationMapper.class);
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
        var last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"external-gateway":{"platform":{"ingressPortPool":{"from":20000,"to":20003}}}}
                """);
        when(components.selectLatestSuccess(MANAGEMENT, "istio")).thenReturn(last);
        when(transactions.getTransaction(any())).thenAnswer(call -> {
            TransactionDefinition tx = call.getArgument(0);
            assertThat(tx.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            return new SimpleTransactionStatus();
        });
        ports = new GpuAdmissionPorts(clusters, rows, components, clients, new GpuQuotaWebhookProperties(), transactions);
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
        row.setOwnerKind("GPU_ADMISSION");
        row.setAppId(APP);
        row.setServiceKey(CLUSTER);
        row.setProtocol("HTTPS_R");
        row.setStatus("ACTIVE");
        return row;
    }

    private static PlatformIngressPort released(int port, int minutesAgo) {
        var row = held(port);
        row.setStatus("RELEASED");
        row.setReleasedAt(Date.from(Instant.now().minusSeconds(minutesAgo * 60L)));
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

    @Test
    void previewIntersectsTheActualPoolWithCompleteAllocationsAndDoesNotReserve() {
        api.get(SERVICE, service(port(19999), port(20000), port(20001), port(20002), port(20003), port(20004)));
        var app = held(20000);
        app.setOwnerKind("APP");
        app.setAppId("app-other");
        var missingTimestamp = released(20002, 30);
        missingTimestamp.setReleasedAt(null);
        when(rows.selectByCluster(MANAGEMENT)).thenReturn(List.of(app, released(20001, 5), missingTimestamp,
                released(20003, 15)));
        assertThat(ports.preview(CLUSTER)).isEqualTo(new GpuAdmissionPorts.Binding(MANAGEMENT, CLUSTER, 20003, api.client));
        verify(rows).selectActiveByService(APP, CLUSTER);
        verify(rows).selectByCluster(MANAGEMENT);
        verifyNoMoreInteractions(rows);
        verifyNoInteractions(transactions);
    }

    @Test
    void previewRefusesToFallBackToBusyOrUndeclaredPorts() {
        api.get(SERVICE, service(port(20001), port(20002), port(20004)));
        when(rows.selectByCluster(MANAGEMENT)).thenReturn(List.of(held(20001), released(20002, 9)));
        assertThatThrownBy(() -> ports.preview(CLUSTER)).hasMessageContaining("独占 NodePort");
        when(components.countRunning(MANAGEMENT, "istio")).thenReturn(1);
        assertThatThrownBy(() -> ports.preview(CLUSTER)).hasMessageContaining("Istio 操作完成");
        verify(rows, never()).insert(any());
        verify(rows, never()).reactivate(any());
    }

    @Test
    void existingBindingIsReusedAcrossNamespacesButItsLiveNodePortIsRechecked() {
        var row = held(20002);
        when(rows.selectActiveByService(APP, CLUSTER)).thenReturn(row);
        when(rows.lockGpuAdmission(CLUSTER)).thenReturn(row);
        ports.withLock(CLUSTER, true, b -> assertThat(b.port()).isEqualTo(20002));
        verify(rows, never()).insert(any());
        verify(rows, never()).reactivate(any());
        verifyNoInteractions(components);
        api.get(SERVICE, service(new ServicePortBuilder(port(20002)).withNodePort(30002).build()));
        assertThatThrownBy(() -> ports.preview(CLUSTER)).hasMessageContaining("NodePort");
    }

    @Test
    void lostReactivationRacesAdvanceAndOnlyCooledRowsAreClaimed() {
        when(rows.selectByCluster(MANAGEMENT)).thenReturn(List.of(
                released(20000, 5), released(20001, 11), released(20002, 15)));
        when(rows.reactivate(any())).thenReturn(0, 1);
        when(rows.lockGpuAdmission(CLUSTER)).thenReturn(held(20002));
        ports.withLock(CLUSTER, true, b -> assertThat(b.port()).isEqualTo(20002));
        var claims = ArgumentCaptor.forClass(PlatformIngressPort.class);
        verify(rows, times(2)).reactivate(claims.capture());
        assertThat(claims.getAllValues()).extracting(PlatformIngressPort::getId).containsExactly(20001L, 20002L);
        for (var claim : claims.getAllValues()) {
            assertThat(claim.getCreatedAt().getTime() - claim.getCooldownCutoff().getTime()).isEqualTo(600_000L);
            assertThat(claim.getOwnerKind()).isEqualTo("GPU_ADMISSION");
            assertThat(claim.getProtocol()).isEqualTo("HTTPS_R");
        }
        verify(rows, never()).insert(any());
    }

    @Test
    void aDuplicateKeyRetriesAgainstTheLatestAllocationAndCommitsBeforeNetworkChanges() {
        when(rows.selectByCluster(MANAGEMENT)).thenReturn(List.of()).thenReturn(List.of(held(20000)));
        when(rows.insert(any())).thenThrow(new DuplicateKeyException("uk_ingress_port")).thenReturn(1);
        when(rows.lockGpuAdmission(CLUSTER)).thenReturn(held(20001));
        assertThatThrownBy(() -> ports.withLock(CLUSTER, true, b -> {
            assertThat(b.port()).isEqualTo(20001);
            throw new IllegalStateException("route timeout");
        })).hasMessageContaining("route timeout");
        var order = inOrder(rows, transactions);
        var claim = ArgumentCaptor.forClass(PlatformIngressPort.class);
        order.verify(rows).insert(claim.capture());
        order.verify(transactions).rollback(any());
        order.verify(rows).insert(claim.capture());
        order.verify(transactions).commit(any());
        order.verify(rows).lockGpuAdmission(CLUSTER);
        order.verify(transactions).rollback(any());
        var assigned = claim.getValue();
        assertThat(assigned.getPort()).isEqualTo(20001);
        assertThat(assigned.getClusterId()).isEqualTo(MANAGEMENT);
        assertThat(assigned.getServiceKey()).isEqualTo(CLUSTER);
        assertThat(assigned.getNamespace()).isEqualTo("platform-system");
        assertThat(assigned.getAppId()).isEqualTo(APP);
        verify(rows, never()).releaseService(any(), any(), any());
    }

    @Test
    void repeatedReservationConflictStopsWithoutRunningTheGatewayTask() {
        when(rows.insert(any())).thenThrow(new DuplicateKeyException("uk_ingress_port"));
        assertThatThrownBy(() -> ports.withLock(CLUSTER, true, b -> { throw new AssertionError(); }))
                .hasMessageContaining("分配冲突");
        verify(rows, times(3)).insert(any());
        verify(rows, never()).lockGpuAdmission(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"app", "owner", "cluster", "namespace", "protocol", "management"})
    void refusesForeignOrRepurposedRowsBeforeCleanup(String mismatch) {
        var row = held(20001);
        switch (mismatch) {
            case "app" -> row.setAppId("app-other");
            case "owner" -> row.setOwnerKind("APP");
            case "cluster" -> row.setServiceKey("other");
            case "namespace" -> row.setNamespace("tenant");
            case "protocol" -> row.setProtocol("HTTPS");
            case "management" -> row.setClusterId("old-mgmt");
        }
        when(rows.lockGpuAdmission(CLUSTER)).thenReturn(row);
        assertThatThrownBy(() -> ports.withLock(CLUSTER, false, ports::release)).hasMessageContaining("归属已变化");
        verify(rows, never()).releaseService(any(), any(), any());
    }

    @Test
    void cleanupNeverReservesAndOnlyReleasesAnExistingLockedRowExactlyOnce() {
        when(rows.lockGpuAdmission(CLUSTER)).thenReturn(null, held(20001), held(20001));
        when(rows.releaseService(eq(APP), eq(CLUSTER), any(Date.class))).thenReturn(1, 0);
        ports.withLock(CLUSTER, false, ports::release);
        verify(rows, never()).releaseService(any(), any(), any());
        ports.withLock(CLUSTER, false, ports::release);
        verify(rows).releaseService(eq(APP), eq(CLUSTER), any(Date.class));
        assertThatThrownBy(() -> ports.withLock(CLUSTER, false, ports::release)).hasMessageContaining("释放失败");
        verify(rows, never()).insert(any());
        verify(rows, never()).reactivate(any());
        verify(transactions).rollback(any());
    }
}

package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformIngressPortMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.services.IngressPortService.PortRange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证入口端口的预留、启用和释放。 */
class IngressPortServiceTest {

    private static final String C = "c1";
    private static final PortRange POOL = new PortRange(20000, 20009);
    private static final Instant NOW = Instant.parse("2026-11-08T10:00:00Z");

    private PlatformIngressPortMapper mapper;
    private K8sAppClient components;
    private IngressPortService svc;
    private PlatformComponentOperationMapper operations;
    private final List<PlatformIngressPort> rows = new ArrayList<>();

    @BeforeEach
    void setUp() {
        mapper = mock(PlatformIngressPortMapper.class);
        components = mock(K8sAppClient.class);
        operations = mock(PlatformComponentOperationMapper.class);
        svc = new IngressPortService(mapper, components, operations, Clock.fixed(NOW, ZoneId.of("UTC")));
        rows.clear();
        when(mapper.selectByCluster(C)).thenReturn(rows);
        // 20002 未在 Service 上声明
        when(components.servicePorts(C, "istio-system", "external-gateway"))
                .thenReturn(List.of(80, 443, 20000, 20001, 20003, 20004, 20005));
        when(mapper.insert(any())).thenReturn(1);
        when(mapper.reactivate(any())).thenReturn(1);
        when(mapper.updateProtocol(any())).thenReturn(1);
    }

    private static PlatformIngressPort row(long id, int port, String status, Instant releasedAt) {
        PlatformIngressPort r = new PlatformIngressPort();
        r.setId(id);
        r.setClusterId(C);
        r.setPort(port);
        r.setNamespace("other");
        r.setAppId("other-app");
        r.setServiceKey("x");
        r.setProtocol("HTTP");
        r.setStatus(status);
        r.setReleasedAt(releasedAt == null ? null : Date.from(releasedAt));
        return r;
    }

    @Test
    void resyncOnlyActiveHttpsNamespacesOncePerNamespace() {
        List<String> protocols = List.of("HTTPS", "HTTP", "HTTPS_R", "HTTPS", "HTTPS", "HTTPS");
        List<String> namespaces = List.of("shop", "plain", "draft", "billing", "shop", "old");
        for (int i = 0; i < protocols.size(); i++) {
            PlatformIngressPort port = row(i + 1, 20000 + i, i == 5 ? "RELEASED" : "ACTIVE", i == 5 ? NOW : null);
            port.setNamespace(namespaces.get(i));
            port.setProtocol(protocols.get(i));
            rows.add(port);
        }

        assertThat(svc.httpsNamespaces(C)).containsExactly("billing", "shop");
    }

    private PlatformIngressPort holdApi() {
        PlatformIngressPort mine = row(9, 20003, "ACTIVE", null);
        mine.setAppId("app1");
        mine.setNamespace("shop");
        mine.setServiceKey("api");
        when(mapper.selectActiveByService("app1", "api")).thenReturn(mine);
        return mine;
    }

    @Test
    void reusesExistingPortForSameService() {
        holdApi();
        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTP", POOL)).isEqualTo(20003);
        verify(mapper, never()).insert(any());
    }

    @Test
    void picksLowestFreeDeclaredPort() {
        rows.add(row(1, 20000, "ACTIVE", null));
        rows.add(row(2, 20001, "RELEASED", NOW.minusSeconds(60)));   // 冷却中
        assertThat(svc.allocate(C, "shop", "app1", "web", "HTTP", POOL)).isEqualTo(20003);
        verify(mapper).insert(any());
    }

    @Test
    void reusesReleasedRowAfterCooldown() {
        PlatformIngressPort previous = row(1, 20000, "RELEASED", NOW.minusSeconds(11 * 60));
        previous.setProtocol("HTTPS");
        rows.add(previous);
        assertThat(svc.allocate(C, "shop", "app1", "web", "TCP", POOL)).isEqualTo(20000);
        verify(mapper).reactivate(argThat(row -> "TCP".equals(row.getProtocol())));
        verify(mapper, never()).insert(any());
    }

    @Test
    void middlewareClaimsAreRecordedWithTheirOwnerKindAndAppClaimsDefaultToApp() {
        svc.lock(C, "shop", PlatformIngressPort.OWNER_MIDDLEWARE, "mwi_1", "rw", "TCP", POOL);
        svc.lock(C, "shop", "app1", "web", "HTTP", POOL);
        ArgumentCaptor<PlatformIngressPort> cap = ArgumentCaptor.forClass(PlatformIngressPort.class);
        verify(mapper, times(2)).insert(cap.capture());
        assertThat(cap.getAllValues().get(0).getOwnerKind()).isEqualTo("MIDDLEWARE");
        assertThat(cap.getAllValues().get(0).getAppId()).isEqualTo("mwi_1");
        assertThat(cap.getAllValues().get(1).getOwnerKind()).isEqualTo("APP");
    }

    @Test
    void retriesOnDuplicateKey() {
        doThrow(new DuplicateKeyException("dup")).doReturn(1).when(mapper).insert(any());
        assertThat(svc.allocate(C, "shop", "app1", "web", "HTTP", POOL)).isEqualTo(20001);
        verify(mapper, times(2)).insert(any());
    }

    @Test
    void exhaustedPoolFails() {
        for (int p : List.of(20000, 20001, 20003, 20004, 20005)) {
            rows.add(row(p, p, "ACTIVE", null));
        }
        assertThatThrownBy(() -> svc.allocate(C, "shop", "app1", "web", "HTTP", POOL))
                .hasMessageContaining("端口池已用完");
    }

    @Test
    void protocolSwitchKeepsPort() {
        holdApi();
        assertThat(svc.allocate(C, "shop", "app1", "api", "TCP", POOL)).isEqualTo(20003);
        verify(mapper).updateProtocol(argThat(row -> row.getId() == 9L && "TCP".equals(row.getProtocol())));
    }

    @Test
    void httpsAllocationActivatesNewAndReclaimedPorts() {
        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTPS", POOL)).isEqualTo(20000);
        verify(mapper).insert(argThat(row -> "HTTPS".equals(row.getProtocol())));
        PlatformIngressPort previous = row(4, 20004, "RELEASED", NOW.minusSeconds(60));
        previous.setAppId("app1");
        previous.setServiceKey("web");
        rows.add(previous);
        assertThat(svc.allocate(C, "shop", "app1", "web", "HTTPS", POOL)).isEqualTo(20004);
        verify(mapper).reactivate(argThat(row -> "HTTPS".equals(row.getProtocol())));
    }

    @Test
    void httpsDraftReservesOnlyThePortAndPrecheckActivatesIt() {
        assertThat(svc.lock(C, "shop", "app1", "api", "HTTPS", POOL)).isTrue();
        ArgumentCaptor<PlatformIngressPort> cap = ArgumentCaptor.forClass(PlatformIngressPort.class);
        verify(mapper).insert(cap.capture());
        PlatformIngressPort draft = cap.getValue();
        assertThat(draft.getProtocol()).isEqualTo("HTTPS_R");

        when(mapper.selectActiveByService("app1", "api")).thenReturn(draft);
        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTPS", POOL)).isEqualTo(20000);
        assertThat(draft.getProtocol()).isEqualTo("HTTPS");
        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTPS", POOL)).isEqualTo(20000);
        verify(mapper).updateProtocol(draft);
    }

    @Test
    void savingAnHttpsDraftOnAReclaimedPortStillReservesIt() {
        PlatformIngressPort previous = row(4, 20004, "RELEASED", NOW.minusSeconds(60));
        previous.setAppId("app1");
        previous.setServiceKey("web");
        previous.setProtocol("HTTPS");
        rows.add(previous);
        assertThat(svc.lock(C, "shop", "app1", "web", "HTTPS", POOL)).isTrue();
        verify(mapper).reactivate(argThat(row -> IngressPortService.HTTPS_RESERVED.equals(row.getProtocol())));
    }

    @Test
    void draftsPreserveLiveProtocolAndOnlyPrecheckChangesIt() {
        PlatformIngressPort live = holdApi();
        assertThat(svc.lock(C, "shop", "app1", "api", "HTTPS", POOL)).isFalse();
        assertThat(live.getProtocol()).isEqualTo("HTTP");
        verify(mapper, never()).updateProtocol(any());

        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTPS", POOL)).isEqualTo(20003);
        assertThat(live.getProtocol()).isEqualTo("HTTPS");
        assertThat(svc.lock(C, "shop", "app1", "api", "HTTPS", POOL)).isFalse();
        assertThat(svc.lock(C, "shop", "app1", "api", "HTTP", POOL)).isFalse();
        assertThat(live.getProtocol()).isEqualTo("HTTPS");
        verify(mapper).updateProtocol(any());

        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTP", POOL)).isEqualTo(20003);
        assertThat(live.getProtocol()).isEqualTo("HTTP");
        verify(mapper, times(2)).updateProtocol(any());
    }

    @Test
    void reservedProtocolCannotBeSubmittedAsAPublicProtocol() {
        holdApi();
        assertThatThrownBy(() -> svc.lock(C, "shop", "app1", "api", "HTTPS_R", POOL))
                .hasMessageContaining("协议");
        assertThatThrownBy(() -> svc.allocate(C, "shop", "app1", "api", "HTTPS_R", POOL))
                .hasMessageContaining("协议");
        verify(mapper, never()).updateProtocol(any());
    }

    @Test
    void allocationFailsIfThePortBelongsToAnotherNamespaceOrWasReleasedMeanwhile() {
        holdApi();
        assertThatThrownBy(() -> svc.allocate(C, "other", "app1", "api", "HTTPS", POOL))
                .hasMessageContaining("命名空间");
        verify(mapper, never()).updateProtocol(any());
        when(mapper.updateProtocol(any())).thenReturn(0);
        assertThatThrownBy(() -> svc.allocate(C, "shop", "app1", "api", "HTTPS", POOL))
                .hasMessageContaining("归属");
    }

    @Test
    void concurrentDraftDoesNotPreventPrecheckFromActivatingThePort() {
        PlatformIngressPort draft = holdApi();
        draft.setProtocol(IngressPortService.HTTPS_RESERVED);
        when(mapper.selectActiveByService("app1", "api")).thenReturn(null, draft);
        doThrow(new DuplicateKeyException("uk_ingress_active_service")).when(mapper).insert(any());
        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTPS", POOL)).isEqualTo(20003);
        verify(mapper).updateProtocol(argThat(row -> "HTTPS".equals(row.getProtocol())));
    }

    @Test
    void releaseMarksRowsReleased() {
        svc.release("app1", "api");
        verify(mapper).releaseService(eq("app1"), eq("api"), any());
        svc.releaseApp("app1");
        verify(mapper).releaseApp(eq("app1"), any());
    }

    @Test
    void activeOutsideFiltersByRange() {
        rows.add(row(1, 20000, "ACTIVE", null));
        rows.add(row(2, 20500, "ACTIVE", null));
        rows.add(row(3, 20600, "RELEASED", NOW));
        assertThat(svc.activeOutside(C, new PortRange(20000, 20099)))
                .extracting(PlatformIngressPort::getPort).containsExactly(20500);
    }

    @Test
    void portRangeBasics() {
        assertThat(POOL.size()).isEqualTo(10);
        assertThat(POOL.contains(20009)).isTrue();
        assertThat(POOL.contains(20010)).isFalse();
        verify(mapper, never()).updateProtocol(any());
    }

    @Test
    void currentPoolComesFromTheLastSuccessfulIstioOperation() {
        PlatformComponentOperation last =
                new PlatformComponentOperation();
        last.setValuesSnapshot("{\"external-gateway\":{\"platform\":{\"ingressPortPool\":{\"from\":20000,\"to\":20099}}}}");
        when(operations.selectLatestSuccess(C, "istio")).thenReturn(last);
        assertThat(svc.currentPool(C)).isEqualTo(new PortRange(20000, 20099));
        // 卸载记录即使带有旧快照，也不能再分配其中的端口。
        last.setAction("UNINSTALL");
        assertThat(svc.currentPool(C)).isNull();
        when(operations.selectLatestSuccess("c2", "istio")).thenReturn(null);
        assertThat(svc.currentPool("c2")).isNull();
    }

    // ------------------------------------------------------------ 终审修复

    @Test
    void lockKeepsProtocolOfAnAlreadyHeldPort() {
        // 保存时不改协议：已上线的 HTTP 路由还挂着，协议在发布 PRECHECK 才按快照改（I1）
        holdApi();

        assertThat(svc.lock(C, "shop", "app1", "api", "TCP", POOL)).isFalse();
        verify(mapper, never()).updateProtocol(any());
    }

    @Test
    void lockReportsANewlyCreatedPort() {
        assertThat(svc.lock(C, "shop", "app1", "api", "HTTP", POOL)).isTrue();
        verify(mapper).insert(any());
    }

    @Test
    void concurrentAllocationForTheSameServiceReturnsTheWinnersPort() {
        // 同一服务两个请求并发：后到的撞 (app_id, service_key) ACTIVE 唯一键，拿赢家的端口，不另占一个（I2）
        PlatformIngressPort winner = row(5, 20004, "ACTIVE", null);
        winner.setAppId("app1");
        winner.setNamespace("shop");
        winner.setServiceKey("api");
        when(mapper.selectActiveByService("app1", "api")).thenReturn(null, winner);
        doThrow(new DuplicateKeyException("uk_ingress_active_service")).when(mapper).insert(any());

        assertThat(svc.lock(C, "shop", "app1", "api", "HTTP", POOL)).isFalse();
        verify(mapper, times(1)).insert(any());
    }

    @Test
    void currentPoolRefusedWhileAnIstioOperationRuns() {
        // 组件变更进行中：网关 Service 端口可能正在缩，此时分配可能落进被删的段（I5）
        when(operations.countRunning(C, "istio")).thenReturn(1);

        assertThatThrownBy(() -> svc.currentPool(C)).hasMessageContaining("Istio");
    }

    // ------------------------------------------------------------ M1 / M2

    @Test
    void reallocationPrefersTheServicesPreviousPortEvenDuringCooldown() {
        // 下线再上线：上次用的端口还没被别人占 → 拿回原端口（不受冷却限制），地址不变
        PlatformIngressPort previous = row(4, 20004, "RELEASED", NOW.minusSeconds(60));
        previous.setAppId("app1");
        previous.setServiceKey("api");
        rows.add(previous);

        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTP", POOL)).isEqualTo(20004);
        verify(mapper).reactivate(any());
        verify(mapper, never()).insert(any());
    }

    @Test
    void previousPortTakenByAnotherServiceFallsBackToTheLowestFree() {
        // 原端口被别的服务拿走又释放过（行的归属已变）→ 不算「自己的」，按常规找最小空闲端口
        PlatformIngressPort taken = row(4, 20004, "RELEASED", NOW.minusSeconds(60));
        rows.add(taken);

        assertThat(svc.allocate(C, "shop", "app1", "api", "HTTP", POOL)).isEqualTo(20000);
    }

    @Test
    void namespaceListenerLimitRejectedAtAllocation() {
        // ListenerSet 最多 64 条 listener：满了在保存时就拦，不能等到同步时让整个命名空间的发布失败
        List<PlatformIngressPort> full = new ArrayList<>();
        for (int i = 0; i < IngressPortService.MAX_LISTENERS_PER_NAMESPACE; i++) {
            full.add(row(100 + i, 21000 + i, "ACTIVE", null));
        }
        when(mapper.selectActiveByNamespace(C, "shop")).thenReturn(full);

        assertThatThrownBy(() -> svc.lock(C, "shop", "app1", "api", "HTTP", POOL)).hasMessageContaining("64");
        verify(mapper, never()).insert(any());
    }
}

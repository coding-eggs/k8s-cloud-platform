package com.coding.platformapi.services;

import com.coding.platformapi.app.AppSnapshot;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.common.models.k8s.dto.ServicePortDTO;
import com.coding.common.models.app.NodePortUseDTO;
import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareExposeMapper;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformMiddlewareExpose;
import com.coding.platformapi.k8s.K8sAppClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证服务端口预留的归属和复用条件。 */
class NodePortAllocatorTest {

    private final K8sAppClient client = mock(K8sAppClient.class);
    private final PlatformAppServiceMapper services = mock(PlatformAppServiceMapper.class);
    private final PlatformMiddlewareExposeMapper middleware =
            mock(PlatformMiddlewareExposeMapper.class);
    private final NodePortAllocator allocator = new NodePortAllocator(client, services, middleware, new Random(7));
    private PlatformApplication app;

    @BeforeEach
    void setUp() {
        app = new PlatformApplication();
        app.setId("app1");
        app.setClusterId("c1");
        app.setNamespace("demo");
        app.setSlug("shop");
    }

    private static NodePortUseDTO use(String ns, String name, int port) {
        NodePortUseDTO u = new NodePortUseDTO();
        u.setNamespace(ns);
        u.setName(name);
        u.setNodePort(port);
        return u;
    }

    private static Map<String, Object> nodeport(Integer port) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("port", 8080);
        d.put("expose", "nodeport");
        if (port != null) {
            d.put("nodePort", port);
        }
        return d;
    }

    private static PlatformAppService saved(String appId, String key, int nodePort) {
        PlatformAppService s = new PlatformAppService();
        s.setAppId(appId);
        s.setServiceKey(key);
        s.setDesiredJson("{\"port\":80,\"expose\":\"nodeport\",\"nodePort\":" + nodePort + "}");
        return s;
    }

    @Test
    void onlyTheCurrentServiceCanRetainAnExistingPortOutsideTheNewRange() {
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("demo", "shop-api", 20001)));
        Map<String, Object> desired = nodeport(20001);
        assertThat(allocator.assign(app, "api", desired)).isEqualTo(desired);
        allocator.checkRelease(app, new AppSnapshot(Map.of("api", desired), List.of()));
        assertThatThrownBy(() -> allocator.assign(app, "api", nodeport(20002))).hasMessageContaining("30000");
        assertThatThrownBy(() -> allocator.assign(app, "web", desired)).hasMessageContaining("30000");
        when(client.usedNodePorts("c1")).thenReturn(List.of());
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of(saved("app1", "api", 20001)));
        assertThatThrownBy(() -> allocator.checkRelease(app, new AppSnapshot(Map.of("api", desired), List.of())))
                .hasMessageContaining("30000");
    }

    @Test
    void emptyNodePortGetsAFreePortInTheSafeRangeWrittenIntoDesired() {
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("x", "a", 30000), use("istio-system", "gw", 20000)));
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of(saved("app9", "web", 30001)));

        Map<String, Object> out = allocator.assign(app, "api", nodeport(null));

        int p = (Integer) out.get("nodePort");
        assertThat(p).isBetween(30000, 32767).isNotIn(30000, 30001);
    }

    @Test
    void filledNodePortTakenByAnotherServiceIsRejected() {
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("other", "svc", 31000)));
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of());

        assertThatThrownBy(() -> allocator.assign(app, "api", nodeport(31000)))
                .hasMessageContaining("31000").hasMessageNotContaining("other").hasMessageNotContaining("svc")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
    }

    @Test
    void filledNodePortSavedByAnotherAppServiceIsRejected() {
        when(client.usedNodePorts("c1")).thenReturn(List.of());
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of(saved("app9", "web", 31000)));

        assertThatThrownBy(() -> allocator.assign(app, "api", nodeport(31000)))
                .hasMessageContaining("31000").hasMessageNotContaining("app9")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
    }

    @Test
    void theServicesOwnPortIsNotAConflict() {
        // 自己线上 Service（shop-api）和自己的台账行占着的端口，重复保存不算冲突
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("demo", "shop-api", 31000)));
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of(saved("app1", "api", 31000)));

        Map<String, Object> out = allocator.assign(app, "api", nodeport(31000));

        assertThat(out.get("nodePort")).isEqualTo(31000);
    }

    @Test
    void nonNodePortDesiredIsLeftAlone() {
        Map<String, Object> d = new HashMap<>(Map.of("port", 8080, "expose", "gateway-http"));

        assertThat(allocator.assign(app, "api", d)).isEqualTo(d);
        verify(client, never()).usedNodePorts("c1");
    }

    @Test
    void fullRangeIsAnError() {
        Set<Integer> all = IntStream.rangeClosed(30000, 32767).boxed().collect(Collectors.toSet());
        assertThatThrownBy(() -> NodePortAllocator.pick(all, new Random(1)))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void clusterUnreadableFailsTheSaveInsteadOfGuessing() {
        when(client.usedNodePorts("c1")).thenThrow(new RuntimeException("down"));

        assertThatThrownBy(() -> allocator.assign(app, "api", nodeport(null)))
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isNotEqualTo(10054));
    }

    @Test
    void middlewareAllocatedPortsAreAvoidedButTheEndpointsOwnIsNot() {
        PlatformMiddlewareExpose other = new PlatformMiddlewareExpose();
        other.setInstanceId("mwi_other");
        other.setEndpointKey("rw");
        other.setNodePort(31000);
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("x", "a", 31000)));
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of());
        when(middleware.selectNodePortsInCluster("c1")).thenReturn(List.of(other));

        assertThatThrownBy(() -> allocator.assign(app, "api", nodeport(31000)))
                .isInstanceOf(CloudPlatformException.class);
        // 同一个端点再分配：自己的行不算占用（集群里没有别人占 31000 时可以拿到它）
        when(client.usedNodePorts("c1")).thenReturn(List.of());
        Set<Integer> got = new HashSet<>();
        for (int i = 0; i < 50; i++) {
            got.add(allocator.allocate("c1", "shop", "orders-expose-rw", "mwi_other", "rw"));
        }
        assertThat(got).allMatch(p -> p >= 30000 && p <= 32767);
    }

    private ServiceDTO service(Integer... numbers) {
        ServiceDTO s = new ServiceDTO();
        s.setType("NodePort");
        s.setName("web");
        s.setNamespace("team");
        s.setClusterId("c1");
        ArrayList<ServicePortDTO> rows = new ArrayList<ServicePortDTO>();
        for (Integer number : numbers) {
            ServicePortDTO row = new ServicePortDTO();
            row.setPort(80 + rows.size());
            row.setNodePort(number);
            rows.add(row);
        }
        s.setPorts(rows);
        return s;
    }

    @Test void independentServiceReservesExplicitPortsBeforePickingFreeOnes() {
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("istio", "gw", 30001)));
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of(saved("app9", "api", 30002)));
        ServiceDTO s = service(null, 30000, null);
        allocator.assignService(s, null);
        assertThat(s.getPorts()).extracting(ServicePortDTO::getNodePort)
                .contains(30000).doesNotContain(30001, 30002).doesNotHaveDuplicates().doesNotContainNull();
        for (Integer p : List.of(30001, 30002, 29999, 32768)) {
            assertThatThrownBy(() -> allocator.assignService(service(p), null)).isInstanceOf(CloudPlatformException.class);
        }
        assertThatThrownBy(() -> allocator.assignService(service(30000, 30000), null)).hasMessageContaining("重复");
    }

    @Test void outsidePoolCanOnlyStayOnOriginalServicePort() {
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("team", "web", 20001), use("other", "web", 31000)));
        ServiceDTO live = service(20001);
        ServiceDTO edit = service(null, 31001);
        allocator.assignService(edit, live);
        assertThat(edit.getPorts().getFirst().getNodePort()).isEqualTo(20001);
        assertThatThrownBy(() -> allocator.assignService(service(20002), live)).hasMessageContaining("30000");
        assertThatThrownBy(() -> allocator.assignService(service(31000), live))
                .hasMessageContaining("31000")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
        assertThatThrownBy(() -> allocator.assignService(service(31001, 20001), live)).hasMessageContaining("30000");
        allocator.assignService(service(31001), live);
    }

    @Test void loadBalancerHealthAndTrafficUseSeparatePorts() {
        ServiceDTO s = service((Integer) null);
        s.setType("LoadBalancer");
        s.setExternalTrafficPolicy("Local");
        allocator.assignService(s, null);
        assertThat(s.getHealthCheckNodePort()).isBetween(30000, 32767)
                .isNotEqualTo(s.getPorts().getFirst().getNodePort());
        s.setHealthCheckNodePort(s.getPorts().getFirst().getNodePort());
        assertThatThrownBy(() -> allocator.assignService(s, null)).hasMessageContaining("重复");
    }

    @Test void internalServiceDoesNotRequireClusterWideRead() {
        ServiceDTO s = service((Integer) null);
        s.setType("ClusterIP");
        allocator.assignService(s, null);
        verify(client, never()).usedNodePorts("c1");
        s.getPorts().getFirst().setNodePort(31000);
        assertThatThrownBy(() -> allocator.assignService(s, null)).hasMessageContaining("NodePort");
    }

    @Test void rollbackChecksOtherReservationsAndReadsTheClusterOnlyOnce() {
        when(client.usedNodePorts("c1")).thenReturn(List.of(use("demo", "shop-api", 31000)));
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of(saved("app1", "api", 31000)));
        AppSnapshot snapshot = new AppSnapshot(Map.of("api", nodeport(31000), "db", nodeport(31001)), List.of());
        allocator.checkRelease(app, snapshot);
        verify(client).usedNodePorts("c1");
        when(services.selectNodePortServicesInCluster("c1")).thenReturn(List.of(saved("app2", "api", 31000)));
        assertThatThrownBy(() -> allocator.checkRelease(app, snapshot))
                .hasMessageContaining("31000")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
    }
}

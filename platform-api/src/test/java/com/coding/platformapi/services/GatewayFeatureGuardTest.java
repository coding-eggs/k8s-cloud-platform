package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.BaseResources;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.models.k8s.dto.GatewayDTO;
import com.coding.common.models.k8s.dto.GrpcRouteDTO;
import com.coding.common.models.k8s.dto.HttpRouteDTO;
import com.coding.common.models.k8s.dto.ParentRefDTO;
import com.coding.common.models.k8s.dto.TcpRouteDTO;
import com.coding.common.models.k8s.dto.TlsRouteDTO;
import com.coding.common.models.k8s.dto.UdpRouteDTO;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sMeshClient;
import com.coding.platformapi.models.ComponentFlagDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证缺少网关依赖时不同路由类型的处理。 */
class GatewayFeatureGuardTest {

    private final K8sClient k8s = mock(K8sClient.class);
    private final K8sMeshClient mesh = mock(K8sMeshClient.class);
    private final ClusterCapabilityService cap = mock(ClusterCapabilityService.class);
    private final ClusterComponentService components = mock(ClusterComponentService.class);
    private final GatewayFeatureGuard guard = new GatewayFeatureGuard(new ComponentFeatureGuard(components), cap, mesh, k8s);
    private final ComponentFlagDTO ready = new ComponentFlagDTO(true, null, List.of());

    @BeforeEach
    void missingIstioWithResidualApi() {
        when(cap.versionsOf("c1", ClusterCapabilityService.GATEWAY_API_GROUP)).thenReturn(List.of("v1"));
        when(components.flags("c1")).thenReturn(Map.of("routes",
                new ComponentFlagDTO(false, "Istio 未安装", List.of("Istio"))));
    }

    @Test
    void missingControllerRejectsAllRouteAndGatewayWritesBeforeDispatch() {
        GatewayService gateway = new GatewayService(k8s, guard);
        GatewayDTO body = scoped(new GatewayDTO());
        body.setGatewayClassName("istio");
        blocked(() -> gateway.create(body));
        blocked(() -> gateway.update(body));
        GatewayClassDTO gatewayClass = scoped(new GatewayClassDTO());
        gatewayClass.setControllerName("istio.io/gateway-controller");
        blocked(() -> guard.requireClass(gatewayClass));

        HttpRouteService http = new HttpRouteService(k8s, guard);
        blocked(() -> http.create(scoped(new HttpRouteDTO())));
        blocked(() -> http.update(scoped(new HttpRouteDTO())));
        GrpcRouteService grpc = new GrpcRouteService(k8s, guard);
        blocked(() -> grpc.create(scoped(new GrpcRouteDTO())));
        blocked(() -> grpc.update(scoped(new GrpcRouteDTO())));
        TcpRouteService tcp = new TcpRouteService(k8s, guard);
        blocked(() -> tcp.create(scoped(new TcpRouteDTO())));
        blocked(() -> tcp.update(scoped(new TcpRouteDTO())));
        TlsRouteService tls = new TlsRouteService(k8s, guard);
        blocked(() -> tls.create(scoped(new TlsRouteDTO())));
        blocked(() -> tls.update(scoped(new TlsRouteDTO())));
        UdpRouteService udp = new UdpRouteService(k8s, guard);
        blocked(() -> udp.create(scoped(new UdpRouteDTO())));
        blocked(() -> udp.update(scoped(new UdpRouteDTO())));
        verifyNoInteractions(k8s);

        http.delete("route", "tenant", "c1", "ns");
        verify(k8s).delete(any(HttpRouteDTO.class));
    }

    @Test
    void providerLookupFailurePreservesTheComponentReason() {
        GatewayDTO gateway = scoped(new GatewayDTO());
        gateway.setGatewayClassName("istio");
        when(mesh.gatewayClassRefs("c1")).thenThrow(new IllegalStateException("unreachable"));
        blocked(() -> guard.requireGateway(gateway));
        verifyNoInteractions(k8s);
    }

    @Test
    void waypointAndTracingRequireAdditionalComponents() {
        GatewayDTO gateway = scoped(new GatewayDTO());
        gateway.setGatewayClassName("istio-waypoint");
        when(components.flags("c1")).thenReturn(Map.of("routes", ready, "ambient-mesh",
                new ComponentFlagDTO(false, "缺少 ztunnel", List.of("Istio"))));
        assertThatThrownBy(() -> guard.requireGateway(gateway)).hasMessageContaining("ztunnel");

        when(components.flags("c1")).thenReturn(Map.of("ambient-mesh", ready, "otel-collection",
                new ComponentFlagDTO(false, "缺少 OTel", List.of("OTel"))));
        guard.requireGateway(gateway);
        assertThatThrownBy(() -> guard.requireTracing("c1")).hasMessageContaining("OTel");
    }

    @Test
    void missingApiRejectsEvenHealthyIstio() {
        when(components.flags("c1")).thenReturn(Map.of("routes", ready));
        when(cap.versionsOf("c1", ClusterCapabilityService.GATEWAY_API_GROUP)).thenReturn(List.of());
        assertThatThrownBy(() -> guard.requireGateway(scoped(new GatewayDTO()))).hasMessageContaining("Gateway API");
        verifyNoInteractions(k8s);
    }

    @Test
    void onlyVerifiedExternalGatewayParentsAreIndependentOfIstio() {
        GatewayClassDTO cls = scoped(new GatewayClassDTO());
        cls.setControllerName("acme.example/ingress");
        cls.setName("acme");
        guard.requireClass(cls);
        when(mesh.gatewayClassRefs("c1")).thenReturn(List.of(cls));
        GatewayDTO gateway = scoped(new GatewayDTO());
        gateway.setGatewayClassName("acme");
        gateway.setName("public");
        guard.requireGateway(gateway);
        when(k8s.list(any(GatewayDTO.class))).thenReturn(List.of(gateway));
        HttpRouteDTO route = scoped(new HttpRouteDTO());
        ParentRefDTO parent = new ParentRefDTO();
        parent.setName("public");
        guard.requireRoute(route, List.of(parent));

        ParentRefDTO other = new ParentRefDTO();
        other.setName("istio");
        blocked(() -> guard.requireRoute(route, List.of(parent, other)));
        parent.setNamespace("other");
        blocked(() -> guard.requireRoute(route, List.of(parent)));
        parent.setNamespace("ns");
        parent.setKind("Service");
        blocked(() -> guard.requireRoute(route, List.of(parent)));
    }

    private static void blocked(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOf(CloudPlatformException.class).hasMessageContaining("Istio 未安装");
    }

    private static <T extends BaseResources> T scoped(T dto) {
        dto.setClusterId("c1");
        dto.setTenantId("tenant");
        dto.setNamespace("ns");
        return dto;
    }
}

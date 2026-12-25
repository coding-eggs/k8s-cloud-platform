package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareExposeRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证中间件对外访问配置与入口资源的关联。 */
class MiddlewareExposeServiceTest {
    @Test
    void removingExposureOnlyUsesAdminForCrdDiscovery() throws IOException {
        try (KubernetesApiFixture admin = new KubernetesApiFixture(); KubernetesApiFixture tenant = new KubernetesApiFixture()) {
            KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
            ResourceAccessResolver access = mock(ResourceAccessResolver.class);
            when(clients.getAdminClient("c")).thenReturn(admin.client);
            when(clients.getTenantClient("c", "t")).thenReturn(tenant.client);
            when(access.resolveNamespacedAccessOrPlatform("t", "c", "shop"))
                    .thenReturn(new ResourceAccessResolver.AccessContext("t", false));
            MiddlewareExposeService service = new MiddlewareExposeService(new MiddlewareClients(access, clients));
            String crd = "httproutes.gateway.networking.k8s.io";
            admin.get("/apis/apiextensions.k8s.io/v1/customresourcedefinitions/" + crd, Map.of(
                    "kind", "CustomResourceDefinition", "apiVersion", "apiextensions.k8s.io/v1",
                    "metadata", Map.of("name", crd)));
            String route = "/apis/gateway.networking.k8s.io/v1/namespaces/shop/httproutes/orders-expose-http";
            String svc = "/api/v1/namespaces/shop/services/orders-expose-http";
            Map<String, String> ok = Map.of("kind", "Status", "apiVersion", "v1", "status", "Success");
            tenant.write("DELETE", route, 200, ok);
            tenant.write("DELETE", svc, 200, ok);
            MiddlewareExposeRequestDTO request = new MiddlewareExposeRequestDTO();
            request.setTenantId("t");
            request.setClusterId("c");
            request.setNamespace("shop");
            request.setInstanceName("orders");
            request.setEndpointKey("http");
            request.setMode("NONE");
            service.apply(request);
            assertThat(tenant.written("DELETE", route)).isNotNull();
            assertThat(tenant.written("DELETE", svc)).isNotNull();
            assertThat(admin.written("DELETE", route)).isNull();
            assertThat(admin.written("DELETE", svc)).isNull();
        }
    }
}

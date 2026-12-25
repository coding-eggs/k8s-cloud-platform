package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareUserListRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 分派规则：哪些 code 能进来、哪些只能改口令。
 */
class MiddlewareUserServiceTest {

    private final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    private final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    private final MiddlewareClients middleware = new MiddlewareClients(access, clients);

    private MiddlewareUserListRequestDTO request() {
        MiddlewareUserListRequestDTO req = new MiddlewareUserListRequestDTO();
        req.setClusterId("c");
        req.setNamespace("shop");
        req.setTenantId("t");
        req.setName("orders");
        req.setInstanceId("id");
        return req;
    }

    @Test
    void accountOperationsUseTenantClientUntilCallerSwitchesBackToPlatformView() {
        MiddlewareUserAdapter adapter = mock(MiddlewareUserAdapter.class);
        when(adapter.code()).thenReturn("mysql");
        MiddlewareUserService service = new MiddlewareUserService(List.of(adapter), middleware);
        KubernetesClient tenant = mock(KubernetesClient.class);
        KubernetesClient admin = mock(KubernetesClient.class);
        when(clients.getTenantClient("c", "t")).thenReturn(tenant);
        when(clients.getAdminClient("c")).thenReturn(admin);
        when(access.resolveNamespacedAccessOrPlatform("t", "c", "shop"))
                .thenReturn(new ResourceAccessResolver.AccessContext("t", false))
                .thenReturn(new ResourceAccessResolver.AccessContext("t", true));
        MiddlewareUserRef ref = new MiddlewareUserRef("orders", "shop", "id");

        service.list("mysql", request());
        verify(adapter).list(tenant, ref);
        verify(clients, never()).getAdminClient("c");
        service.roles("mysql", request());
        verify(adapter).roles(admin, ref);
    }

    @Test
    void expiredNamespaceBindingStopsAccountLookupBeforeChoosingCredentials() {
        MiddlewareUserAdapter adapter = mock(MiddlewareUserAdapter.class);
        when(adapter.code()).thenReturn("mysql");
        MiddlewareUserService service = new MiddlewareUserService(List.of(adapter), middleware);
        when(access.resolveNamespacedAccessOrPlatform("t", "c", "shop"))
                .thenThrow(new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE));
        assertThatThrownBy(() -> service.list("mysql", request())).isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(clients);
    }

    @Test
    void unknownCodeIsRejected() {
        MiddlewareUserService svc = new MiddlewareUserService(List.of(), middleware);

        assertThatThrownBy(() -> svc.adapterFor("oracle"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("暂不支持用户管理");
    }

    @Test
    void redisOnlyAllowsPasswordChange() {
        MiddlewareUserAdapter redis = mock(MiddlewareUserAdapter.class);
        when(redis.code()).thenReturn("redis");
        MiddlewareUserService svc = new MiddlewareUserService(List.of(redis), middleware);

        assertThatThrownBy(() -> svc.requireCreatable("redis"))
                .hasMessageContaining("不支持新增用户");
        assertThatThrownBy(() -> svc.requireDeletable("redis"))
                .hasMessageContaining("不支持删除用户");
        assertThatCode(() -> svc.requirePasswordChangeable("redis")).doesNotThrowAnyException();
    }
}

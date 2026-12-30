package com.coding.k8sserver.controllers.namespace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证命名空间写权限对服务暴露操作的适用范围。 */
class ServiceExposureTest {
    private final KubernetesOperationsFactory factory = mock();
    private final ResourceAccessResolver access = mock();
    private final RestrictedResourceAccess restricted = mock();
    private final ServiceController controller = new ServiceController(factory, access, restricted);

    @Test
    void adminInTenantViewUsesTenantOperationsAndLosesAccessAfterRevocation() {
        when(access.resolveNamespacedAccess("t", "c", "ns"))
                .thenReturn(new ResourceAccessResolver.AccessContext("t", false));
        NamespacedOperations<ServiceDTO> operations = mock();
        when(factory.<ServiceDTO>getNamespacedOperation(ResourceType.SERVICE, "c", "t")).thenReturn(operations);
        ServiceDTO service = new ServiceDTO();
        service.setName("svc");
        service.setNamespace("ns");
        when(operations.create(service)).thenReturn(service);
        when(operations.update(service)).thenReturn(service);
        when(restricted.canManage()).thenReturn(true, true, false);
        // 额外的暴露权限不能把租户的 Service 写入切换到集群管理凭据。
        service.setType("LoadBalancer");
        controller.create("t", "c", service);
        service.setType("ClusterIP");
        service.setExternalIps(List.of("192.0.2.1"));
        controller.update("svc", "t", "c", service);
        // 撤权后继续保留外部地址也必须拒绝，第二次修改不能下发。
        assertThatThrownBy(() -> controller.update("svc", "t", "c", service)).hasMessageContaining("externalIPs");
        verify(operations).create(service);
        verify(operations).update(service);
        verify(factory, never()).getAdminNamespacedOperation(any(), any());
    }

    @Test
    void ordinaryServiceTypesDoNotReadPlatformRoles() {
        ServiceDTO service = new ServiceDTO();
        service.setType("ClusterIP");
        controller.beforeCreate(service, "c");
        service.setType("NodePort");
        controller.beforeUpdate(service, "c");
        verifyNoInteractions(restricted);
    }

    @Test void namespaceWriteDoesNotAuthorizeExternalAddressesOrLoadBalancers() {
        when(access.resolveNamespacedAccess("t", "c", "ns"))
                .thenReturn(new ResourceAccessResolver.AccessContext("t", false));
        ServiceDTO service = new ServiceDTO();
        service.setName("svc");
        service.setNamespace("ns");
        service.setType("LoadBalancer");
        assertThatThrownBy(() -> controller.create("t", "c", service))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("LoadBalancer");
        service.setType("ClusterIP");
        service.setExternalIps(List.of("192.0.2.1"));
        assertThatThrownBy(() -> controller.update("svc", "t", "c", service))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("externalIPs");
        verifyNoInteractions(factory);
    }
}

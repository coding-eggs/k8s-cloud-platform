package com.coding.k8sserver.controllers.namespace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证命名空间写权限对服务暴露操作的适用范围。 */
class ServiceExposureTest {
    private final KubernetesOperationsFactory factory = mock();
    private final ResourceAccessResolver access = mock();
    private final ServiceController controller = new ServiceController(factory, access);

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

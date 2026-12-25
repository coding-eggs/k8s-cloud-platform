package com.coding.k8sserver.controllers.cluster;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.core.GpuDeviceClassCleanup;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证设备类依赖在操作前发生变化时的返回结果。 */
class GpuDeviceClassControllerTest {
    @Test void changedDependenciesAreReportedAsAnActionableBusinessError() {
        ResourceAccessResolver resolver = mock(ResourceAccessResolver.class);
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        KubernetesClient client = mock(KubernetesClient.class);
        when(factory.getAdminClient("cluster")).thenReturn(client);
        NodeController controller = new NodeController(mock(KubernetesOperationsFactory.class), resolver, factory);
        GpuDeviceClass.Delete request = new GpuDeviceClass.Delete("cluster", "card", "uid", "42");
        try (MockedStatic<GpuDeviceClassCleanup> cleanup = mockStatic(GpuDeviceClassCleanup.class)) {
            cleanup.when(() -> GpuDeviceClassCleanup.delete(client, request))
                    .thenThrow(new IllegalArgumentException("仍有依赖或检查未通过，请重新检查清理条件"));
            assertThatThrownBy(() -> controller.deleteDeviceClass(request))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("重新检查");
        }
        verify(resolver).assertClusterAccess("cluster");
    }
}

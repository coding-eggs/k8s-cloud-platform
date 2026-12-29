package com.coding.k8sserver.controllers.cluster;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.core.GpuDeviceClassCleanup;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import static org.assertj.core.api.Assertions.assertThat;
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
                    .thenThrow(new BusinessValidationException("仍有依赖或检查未通过，请重新检查清理条件"));
            assertThatThrownBy(() -> controller.deleteDeviceClass(request))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("重新检查");
        }
        verify(resolver).assertClusterAccess("cluster");
    }

    /** 设备类检查和实际删除都需保留 1005，不能把客户端反序列化消息误作业务提示。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void technicalDeviceClassFailuresKeepTheCodeOnly(boolean deleting) {
        ResourceAccessResolver resolver = mock(ResourceAccessResolver.class);
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        KubernetesClient client = mock(KubernetesClient.class);
        when(factory.getAdminClient("cluster")).thenReturn(client);
        NodeController controller = new NodeController(mock(KubernetesOperationsFactory.class), resolver, factory);
        GpuDeviceClass.Delete request = new GpuDeviceClass.Delete("cluster", "card", "uid", "42");
        try (MockedStatic<GpuDeviceClassCleanup> cleanup = mockStatic(GpuDeviceClassCleanup.class)) {
            IllegalArgumentException technical = new IllegalArgumentException("private-yaml");
            cleanup.when(() -> GpuDeviceClassCleanup.delete(client, request)).thenThrow(technical);
            cleanup.when(() -> GpuDeviceClassCleanup.check(client, "card")).thenThrow(technical);
            assertThatThrownBy(() -> {
                if (deleting) {
                    controller.deleteDeviceClass(request);
                } else {
                    controller.checkDeviceClass(new GpuDeviceClass.Query("cluster", "card"));
                }
            }).isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                assertThat(error.getCode()).isEqualTo(1005);
                assertThat(error.getMsg()).contains("DeviceClass").doesNotContain("private-");
            });
        }
        verify(resolver).assertClusterAccess("cluster");
    }

    /** 未提交检查标识时由真实清理校验拒绝，保留需要先检查依赖的操作提示。 */
    @Test
    void missingIdentityKeepsTheActualCleanupPrompt() {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        NodeController controller = new NodeController(mock(KubernetesOperationsFactory.class),
                mock(ResourceAccessResolver.class), factory);
        GpuDeviceClass.Delete request = new GpuDeviceClass.Delete("cluster", "card", null, null);
        assertThatThrownBy(() -> controller.deleteDeviceClass(request)).hasMessageContaining("请先检查清理依赖");
    }
}

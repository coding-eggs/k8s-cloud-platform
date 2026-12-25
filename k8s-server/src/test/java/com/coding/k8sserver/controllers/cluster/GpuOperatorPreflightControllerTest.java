package com.coding.k8sserver.controllers.cluster;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证 GPU 安装预检的端点权限与身份限制。 */
class GpuOperatorPreflightControllerTest {
    @Test void requiresPlatformBoundaryAndAssertsClusterAccessBeforeAdminClient() {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        ResourceAccessResolver resolver = mock(ResourceAccessResolver.class);
        GpuOperatorPreflightController controller = new GpuOperatorPreflightController(factory, resolver);
        doThrow(new AccessDeniedException("无权访问集群")).when(resolver).assertClusterAccess("other");
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.preflight("other")).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(factory);
    }
}

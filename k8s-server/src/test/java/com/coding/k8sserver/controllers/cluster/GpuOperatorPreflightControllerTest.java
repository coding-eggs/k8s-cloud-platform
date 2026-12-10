package com.coding.k8sserver.controllers.cluster;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class GpuOperatorPreflightControllerTest {
    @Test void requiresPlatformBoundaryAndAssertsClusterAccessBeforeAdminClient() {
        var factory = mock(KubernetesClientFactory.class);
        var resolver = mock(ResourceAccessResolver.class);
        var controller = new GpuOperatorPreflightController(factory, resolver);
        doThrow(new AccessDeniedException("无权访问集群")).when(resolver).assertClusterAccess("other");
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.preflight("other")).isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(factory);
    }
}

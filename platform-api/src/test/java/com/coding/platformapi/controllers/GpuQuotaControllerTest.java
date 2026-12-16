package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sComponentClient;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GpuQuotaControllerTest {
    @Test void protectedNamespacesRemainReadableAndBothMutationsAreBlocked() {
        var protection = new NamespaceProtectionProperties();
        protection.setProtectedNamespaces(List.of("kube-system"));
        var client = mock(K8sComponentClient.class);
        var controller = new GpuQuotaController(client,protection);
        var q = new Query("c","kube-system");
        var change = new Change("c","kube-system","uid",0L,null,null);
        controller.read(q);
        verify(client).gpuQuotas(q);
        assertThatThrownBy(() -> controller.apply(change)).hasMessageContaining("受保护");
        assertThatThrownBy(() -> controller.enable(change)).hasMessageContaining("受保护");
        assertThatThrownBy(() -> controller.disable(change)).hasMessageContaining("受保护");
        verifyNoMoreInteractions(client);
    }
}

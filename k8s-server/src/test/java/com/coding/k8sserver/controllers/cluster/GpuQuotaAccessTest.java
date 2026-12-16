package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.GpuQuotaManagement;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GpuQuotaAccessTest {
    @Test void unregisteredClusterCannotReadApplyOrEnable() {
        var access = mock(ResourceAccessResolver.class);
        var management = mock(GpuQuotaManagement.class);
        var controller = new GpuQuotaController(access,management);
        var change = new Change("other","ns","uid",0L,null,null);
        doThrow(new IllegalStateException("denied")).when(access).assertClusterAccess("other");
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.read(new Query("other","ns"))).hasMessage("denied");
        assertThatThrownBy(() -> controller.apply(change)).hasMessage("denied");
        assertThatThrownBy(() -> controller.enable(change)).hasMessage("denied");
        assertThatThrownBy(() -> controller.disable(change)).hasMessage("denied");
        assertThatThrownBy(() -> controller.refresh(new Query("other","ns"))).hasMessage("denied");
        verifyNoInteractions(management);
    }
}

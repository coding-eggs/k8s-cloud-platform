package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.GpuQuotaManagement;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证未登记集群的 GPU 配额访问限制。 */
class GpuQuotaAccessTest {
    @Test void unregisteredClusterCannotReadOrApply() {
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        GpuQuotaManagement management = mock(GpuQuotaManagement.class);
        GpuQuotaController controller = new GpuQuotaController(access,management);
        GpuNamespaceQuota.Change change = new Change("other","ns","uid",0L,null,null);
        doThrow(new IllegalStateException("denied")).when(access).assertClusterAccess("other");
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.read(new Query("other","ns"))).hasMessage("denied");
        assertThatThrownBy(() -> controller.apply(change)).hasMessage("denied");
        verifyNoInteractions(management);
    }
}

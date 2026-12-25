package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sComponentClient;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证 GPU 配额接口的请求处理。 */
class GpuQuotaControllerTest {
    @Test void protectedNamespacesRemainReadableAndMutationsAreBlocked() {
        NamespaceProtectionProperties protection = new NamespaceProtectionProperties();
        protection.setProtectedNamespaces(List.of("kube-system"));
        K8sComponentClient client = mock(K8sComponentClient.class);
        GpuQuotaController controller = new GpuQuotaController(client,protection);
        GpuNamespaceQuota.Query q = new Query("c","kube-system");
        GpuNamespaceQuota.Change change = new Change("c","kube-system","uid",0L,null,null);
        controller.read(q);
        verify(client).gpuQuotas(q);
        assertThatThrownBy(() -> controller.apply(change)).hasMessageContaining("受保护");
        verifyNoMoreInteractions(client);
    }
}

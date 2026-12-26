package com.coding.platformapi.controllers;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Change;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Query;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.View;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.services.GpuQuotaService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 验证 GPU 配额接口的请求处理。 */
class GpuQuotaControllerTest {
    private final NamespaceProtectionProperties protection = new NamespaceProtectionProperties();
    private final K8sComponentClient client = mock(K8sComponentClient.class);
    private final GpuQuotaController controller = new GpuQuotaController(new GpuQuotaService(client, protection));

    @Test
    void protectedNamespacesRemainReadableAndMutationsAreBlocked() {
        protection.setProtectedNamespaces(List.of("kube-system"));
        Query query = new Query("c", "kube-system");
        Change change = new Change("c", "kube-system", "uid", 0L, null, null);
        View view = new View("uid", 0L, "READY", null, List.of());
        when(client.gpuQuotas(query)).thenReturn(view);

        assertThat(controller.read(query).getData()).isSameAs(view);
        verify(client).gpuQuotas(query);
        assertThatThrownBy(() -> controller.apply(change))
                .isInstanceOfSatisfying(CloudPlatformException.class,
                        error -> assertThat(error.getCode()).isEqualTo(EnumResponseType.ERROR.getCode()))
                .hasMessage("受保护的系统命名空间不可配置 GPU 配额");
        verifyNoMoreInteractions(client);
    }

    @Test
    void unprotectedChangePreservesRevisionLimitsAndRevocations() {
        protection.setProtectedNamespaces(List.of("kube-system"));
        Change change = new Change("c", "team", "uid", 7L, Map.of("gpu-a", BigDecimal.ONE), List.of("gpu-b"));
        View updated = new View("uid", 8L, "READY", null, List.of());
        when(client.applyGpuQuotas(change)).thenReturn(updated);

        assertThat(controller.apply(change).getData()).isSameAs(updated);
        verify(client).applyGpuQuotas(change);
        verifyNoMoreInteractions(client);
    }
}

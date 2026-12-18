package com.coding.k8score.operations.core;

import com.coding.k8score.operations.ServerSideApply;
import java.math.BigDecimal;
import org.mockito.Mockito;
import org.mockito.ArgumentCaptor;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaList;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
import com.coding.k8score.converter.impl.core.CoreV1ResourceQuotaConverter;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CoreV1ResourceQuotaOperationsTest {

    private final KubernetesClient client = mock(KubernetesClient.class);
    private final CoreV1ResourceQuotaOperations ops =
            new CoreV1ResourceQuotaOperations(client, new CoreV1ResourceQuotaConverter());

    @Test void scalarUpdatePreservesExistingGpuResourceKeysAndVersion() {
        var kube = mock(KubernetesClient.class,Mockito.RETURNS_DEEP_STUBS);
        NonNamespaceOperation<ResourceQuota,
                ResourceQuotaList,Resource<ResourceQuota>> ns = mock();
        Resource<ResourceQuota> handle =
                mock(Mockito.RETURNS_DEEP_STUBS);
        Mockito.when(kube.resourceQuotas().inNamespace("ns")).thenReturn(ns);
        Mockito.when(ns.withName("default")).thenReturn(handle);
        var live = new ResourceQuotaBuilder().withNewMetadata().withName("default")
                .withNamespace("ns").withResourceVersion("7").endMetadata().withNewSpec()
                .addToHard("requests.deviceclass.resource.kubernetes.io/rtx-4090-24gb",new Quantity("4")).endSpec().build();
        Mockito.when(handle.get()).thenReturn(live);
        var dto = new ResourceQuotaDTO();
        dto.setNamespace("ns"); dto.setName("default"); dto.setResourceVersion("7"); dto.setRequestsCpu(BigDecimal.ONE);
        var captor = ArgumentCaptor.forClass(ResourceQuota.class);
        Mockito.when(ns.resource(captor.capture())).thenReturn(handle);
        Mockito.when(handle.fieldManager(ServerSideApply.FIELD_MANAGER)
                .forceConflicts().serverSideApply()).thenReturn(live);
        new CoreV1ResourceQuotaOperations(kube,new CoreV1ResourceQuotaConverter()).update(dto);
        assertThat(captor.getValue().getSpec().getHard()).containsKeys("requests.deviceclass.resource.kubernetes.io/rtx-4090-24gb","requests.cpu");
        assertThat(captor.getValue().getMetadata().getResourceVersion()).isEqualTo("7");
    }

    @Test
    void api_version_is_core_v1() {
        assertThat(ops.apiVersion()).isEqualTo("v1");
    }
}

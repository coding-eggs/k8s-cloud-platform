package com.coding.k8score.operations.core;

import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.Eviction;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证驱逐失败时强制选项的适用范围。 */
class NodeEvictionTest {
    private final KubernetesClient client = mock(KubernetesClient.class);
    private final CoreV1NodeOperations ops = new CoreV1NodeOperations(client, null);
    private final String path = "/api/v1/namespaces/shop/pods/web";
    private final Pod pod = new PodBuilder().withNewMetadata().withNamespace("shop").withName("web")
            .withUid("first-uid").withResourceVersion("14").endMetadata().build();

    @ParameterizedTest
    @ValueSource(ints = {403, 409, 429})
    void forceDoesNotDeleteOnOrdinaryApiFailure(int code) {
        KubernetesClientException denied = new KubernetesClientException("refused", code, null);
        when(client.raw(eq(path + "/eviction"), eq("POST"), any())).thenThrow(denied);
        assertThatThrownBy(() -> ops.evict(pod, true)).isSameAs(denied);
        verify(client, never()).raw(any(), eq("DELETE"), any());
    }

    @Test
    void pdbOverrideStillPinsTheOriginalPodVersion() {
        Status status = new StatusBuilder().withCode(429).withNewDetails()
                .addNewCause().withReason("DisruptionBudget").endCause().endDetails().build();
        when(client.raw(eq(path + "/eviction"), eq("POST"), any(Eviction.class)))
                .thenThrow(new KubernetesClientException(status));
        ops.evict(pod, true);
        ArgumentCaptor<DeleteOptions> options = ArgumentCaptor.forClass(DeleteOptions.class);
        verify(client).raw(eq(path), eq("DELETE"), options.capture());
        assertThat(options.getValue().getPreconditions().getUid()).isEqualTo("first-uid");
        assertThat(options.getValue().getPreconditions().getResourceVersion()).isEqualTo("14");
    }
}

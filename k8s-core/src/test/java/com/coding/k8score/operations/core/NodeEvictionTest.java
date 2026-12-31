package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDrainResultDTO;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.Eviction;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.AnyNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.EnumSet;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证驱逐失败时强制选项的适用范围。 */
class NodeEvictionTest {
    /** 逐个记录明确的预算拒绝、限流和身份缺失，前面的失败不影响最后一个 Pod。 */
    @Test
    void drainSeparatesBudgetFromRateLimitWithoutExposingRemoteErrors() {
        KubernetesClient cluster = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        Resource<Node> node = mock();
        AnyNamespaceOperation<Pod, PodList, PodResource> pods = mock();
        when(cluster.nodes().withName("node")).thenReturn(node);
        when(cluster.pods().inAnyNamespace()).thenReturn(pods);
        when(node.get()).thenReturn(new NodeBuilder()
                .withNewMetadata().withName("node").endMetadata().build());
        Pod managed = new PodBuilder(pod).editMetadata().addNewOwnerReference()
                .withKind("ReplicaSet").withController(true).endOwnerReference().endMetadata().build();
        when(pods.list(any(ListOptions.class))).thenReturn(new PodListBuilder()
                .withItems(managed, new PodBuilder(managed).editMetadata().withName("limited").endMetadata().build(),
                        new PodBuilder(managed).editMetadata().withName("missing").withUid(null).endMetadata().build(),
                        new PodBuilder(managed).editMetadata().withName("ok").endMetadata().build()).build());
        Status budget = new StatusBuilder().withCode(429).withMessage("secret-marker").withNewDetails()
                .addNewCause().withReason("DisruptionBudget").endCause().endDetails().build();
        when(cluster.raw(eq(path + "/eviction"), eq("POST"), any(Eviction.class)))
                .thenThrow(new KubernetesClientException(budget));
        when(cluster.raw(eq("/api/v1/namespaces/shop/pods/limited/eviction"), eq("POST"), any(Eviction.class)))
                .thenThrow(new KubernetesClientException("secret-marker", 429, null));

        NodeDrainResultDTO result =
                new CoreV1NodeOperations(cluster, null).drain("node", EnumSet.noneOf(DrainOption.class));
        assertThat(result.getEvicted()).containsExactly("shop/ok");
        assertThat(result.getErrors()).allSatisfy(error -> assertThat(error).doesNotContain("secret-marker"))
                .satisfiesExactly(error -> assertThat(error).contains("shop/web", "预算"),
                        error -> assertThat(error).contains("shop/limited", "429").doesNotContain("预算"),
                        error -> assertThat(error).contains("shop/missing", "身份或版本"));
        verify(cluster, never()).raw(any(), eq("DELETE"), any());
    }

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
        assertThatThrownBy(() -> ops.evict(pod, EnumSet.of(DrainOption.FORCE_ON_PDB))).isSameAs(denied);
        verify(client, never()).raw(any(), eq("DELETE"), any());
    }

    @Test
    void pdbOverrideStillPinsTheOriginalPodVersion() {
        Status status = new StatusBuilder().withCode(429).withNewDetails()
                .addNewCause().withReason("DisruptionBudget").endCause().endDetails().build();
        when(client.raw(eq(path + "/eviction"), eq("POST"), any(Eviction.class)))
                .thenThrow(new KubernetesClientException(status));
        ops.evict(pod, EnumSet.of(DrainOption.FORCE_ON_PDB));
        ArgumentCaptor<DeleteOptions> options = ArgumentCaptor.forClass(DeleteOptions.class);
        verify(client).raw(eq(path), eq("DELETE"), options.capture());
        assertThat(options.getValue().getPreconditions().getUid()).isEqualTo("first-uid");
        assertThat(options.getValue().getPreconditions().getResourceVersion()).isEqualTo("14");
    }
}

package com.coding.k8score.operations.snapshot;

import com.coding.data.models.k8s.SnapshotRun;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.*;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证创建结果丢失后恢复流程对对象身份的核对。 */
class SnapshotCreationReceiptTest {
    final SnapshotRun run=new SnapshotRun();
    final Resource<Pod> named=mock();
    final SnapshotAutomationOperations ops=new SnapshotAutomationOperations(null,null,"demo");

    Pod pod(String uid) {
        run.setId("123"); run.setOwnerToken("unguessable");
        Pod pod=ops.readerPod(run,"image");
        pod.getMetadata().setUid(uid);
        return pod;
    }

    void replay(Pod first) {
        when(named.watch(any(ListOptions.class),any())).thenAnswer(call -> {
            ListOptions options=(ListOptions)call.getArgument(0);
            assertThat(options.getResourceVersion()).isEqualTo("42");
            assertThat(options.getFieldSelector()).isEqualTo("metadata.name=sv-123");
            assertThat(options.getTimeoutSeconds()).isLessThanOrEqualTo(5L);
            Watcher<Pod> watcher=call.getArgument(1);
            watcher.eventReceived(Watcher.Action.ADDED,first);
            return mock(Watch.class);
        });
    }

    @Test void resumesUnsealedLostCreateUsingFirstAdditionAfterCommittedEmptyList() {
        Pod live=pod("original");
        replay(live);
        PodList baseline=new PodListBuilder().withNewMetadata().withResourceVersion("42").endMetadata().build();
        String cursor=SnapshotCreationReceipt.cursor(baseline);
        assertThat(SnapshotCreationReceipt.resolve(named,live,run,null,cursor,p -> "reader".equals(p.getSpec().getContainers().getFirst().getName())))
                .isEqualTo("original");
    }

    @Test void copiedIntentCannotClaimAReplacementOrAnEarlierForeignCreation() {
        Pod first=pod("original"); Pod replacement=pod("replacement"); replay(first);
        assertThatThrownBy(() -> SnapshotCreationReceipt.resolve(named,replacement,run,null,"42",p -> true))
                .isInstanceOf(SnapshotAutomationOperations.UnprovenIdentity.class);
        first.getMetadata().getLabels().remove(SnapshotCreationReceipt.INTENT);
        first.getMetadata().setUid("replacement");
        assertThatThrownBy(() -> SnapshotCreationReceipt.resolve(named,replacement,run,null,"42",p -> true))
                .isInstanceOf(SnapshotAutomationOperations.UnprovenIdentity.class);
    }

    @Test void expiredWatchHistoryRequiresNamedOperatorFollowup() {
        Pod live=pod("original");
        when(named.watch(any(ListOptions.class),any())).thenThrow(new KubernetesClientException("expired",410,null));
        assertThatThrownBy(() -> SnapshotCreationReceipt.resolve(named,live,run,null,"42",p -> true))
                .hasMessageContaining("demo/sv-123").hasMessageContaining("历史已过期");
    }
}

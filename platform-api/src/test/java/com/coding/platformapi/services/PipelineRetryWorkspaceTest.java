package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.common.models.pipeline.PipelineRetryWorkspaceDTO;
import com.coding.common.models.pipeline.PipelineRetryWorkspacesDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.platformapi.k8s.K8sClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证流水线重试关联的工作区信息。 */
class PipelineRetryWorkspaceTest {

    private final PlatformPipelineRunMapper runMapper = mock(PlatformPipelineRunMapper.class);
    private final PlatformPipelineRunLogMapper logMapper = mock(PlatformPipelineRunLogMapper.class);
    private final K8sPipelineClient k8s = mock(K8sPipelineClient.class);
    private final CredentialService credentials = mock(CredentialService.class);
    private final NamespaceAccessGuard access = mock(NamespaceAccessGuard.class);
    private final AuthContext auth =
            mock(AuthContext.class);
    private final PipelineRunService svc =
            new PipelineRunService(runMapper, logMapper, k8s, credentials, access,
                    mock(SourcePreviewService.class), auth, new PipelineRunRecordWriter(runMapper, logMapper),
                    mock(PipelineAutoDeployService.class), mock(PipelineCapabilityService.class));

    @Test
    void theListCarriesCountAndTotalBytes() {
        when(k8s.listRetryWorkspaces("c1", "t1", "ns1")).thenReturn(List.of(
                new PipelineRetryWorkspaceDTO("ws-1", "r1", "2026-10-20T00:00:00Z",
                        "2026-10-21T00:00:00Z", 1024L, false),
                new PipelineRetryWorkspaceDTO("ws-2", "r2", "2026-10-20T01:00:00Z",
                        "2026-10-21T01:00:00Z", 2048L, false)));

        PipelineRetryWorkspacesDTO out = svc.retryWorkspaces("c1", "ns1", "t1");

        assertThat(out.count()).isEqualTo(2);
        assertThat(out.totalBytes()).isEqualTo(3072L);
        assertThat(out.items()).hasSize(2);
    }

    @Test
    void boundPvcWithDeletionTimestampIsDeletingForBothListAndRetry() {
        K8sClient resources = mock(K8sClient.class);
        K8sPipelineClient client = new K8sPipelineClient(null, resources);
        PersistentVolumeClaimDTO pvc = new PersistentVolumeClaimDTO();
        pvc.setName("ws-1");
        pvc.setPhase("Bound");
        pvc.setDeletionTimestamp("2026-12-21T15:41:41Z");
        when(resources.list(ArgumentMatchers.any(PersistentVolumeClaimDTO.class)))
                .thenReturn(List.of(pvc));
        assertThat(client.listRetryWorkspaces("c1", "t1", "ns1")).singleElement()
                .satisfies(item -> assertThat(item.deleting()).isTrue());
        assertThat(client.retryWorkspace("c1", "t1", "ns1", "ws-1").deleting()).isTrue();
        assertThat(client.retryWorkspace("c1", "t1", "ns1", "other")).isNull();
    }

    @Test
    void deletingIsReportedSeparatelyAndNeverSentForDeletionAgain() {
        when(runMapper.selectRunningWorkspacePvcs("c1", "ns1")).thenReturn(List.of("ws-running"));
        when(k8s.listRetryWorkspaces("c1", "t1", "ns1")).thenReturn(List.of(
                new PipelineRetryWorkspaceDTO("ws-deleting", "old", null, null, 1024L, true),
                new PipelineRetryWorkspaceDTO("ws-running", "new", null, null, 1024L, false)));
        PipelineRetryWorkspacesDTO out = svc.retryWorkspaces("c1", "ns1", "t1");
        assertThat(out.deletingCount()).isOne();
        assertThat(out.count()).isZero();
        assertThat(out.totalBytes()).isZero();
        assertThat(out.items()).isEmpty();
        svc.clearRetryWorkspaces("c1", "ns1", "t1");
        verify(k8s, Mockito.never())
                .deleteRetryWorkspace("c1", "t1", "ns1", "ws-deleting");
    }

    @Test
    void clearingDeletesEveryListedWorkspace() {
        when(k8s.listRetryWorkspaces("c1", "t1", "ns1")).thenReturn(List.of(
                new PipelineRetryWorkspaceDTO("ws-1", "r1", null, null, 1024L, false)));

        svc.clearRetryWorkspaces("c1", "ns1", "t1");

        verify(k8s).deleteRetryWorkspace("c1", "t1", "ns1", "ws-1");
    }

    @Test
    void aWorkspaceThatBelongsToARunningRunIsNotOfferedForCleanup() {
        // ⭐ 工作区在运行**创建时**就存在并带平台标签 —— 不过滤的话，任意时刻都会有
        //    「待重试工作区：1 块」，在跑的过程中点「全部清理」就会把在途运行的工作区删掉。
        when(runMapper.selectRunningWorkspacePvcs("c1", "ns1")).thenReturn(List.of("ws-running"));
        when(k8s.listRetryWorkspaces("c1", "t1", "ns1")).thenReturn(List.of(
                new PipelineRetryWorkspaceDTO("ws-running", "r1", null, null, 1024L, false),
                new PipelineRetryWorkspaceDTO("ws-failed", "r2", null, null, 2048L, false)));

        PipelineRetryWorkspacesDTO out = svc.retryWorkspaces("c1", "ns1", "t1");

        assertThat(out.items()).extracting(PipelineRetryWorkspaceDTO::name)
                .containsExactly("ws-failed");
        assertThat(out.count()).isEqualTo(1);
        assertThat(out.totalBytes()).isEqualTo(2048L);
    }

    @Test
    void clearingSkipsAWorkspaceThatIsStillInUse() {
        when(runMapper.selectRunningWorkspacePvcs("c1", "ns1")).thenReturn(List.of("ws-running"));
        when(k8s.listRetryWorkspaces("c1", "t1", "ns1")).thenReturn(List.of(
                new PipelineRetryWorkspaceDTO("ws-running", "r1", null, null, 1024L, false),
                new PipelineRetryWorkspaceDTO("ws-failed", "r2", null, null, 2048L, false)));

        svc.clearRetryWorkspaces("c1", "ns1", "t1");

        verify(k8s).deleteRetryWorkspace("c1", "t1", "ns1", "ws-failed");
        verify(k8s, Mockito.never())
                .deleteRetryWorkspace("c1", "t1", "ns1", "ws-running");
    }

    @Test
    void theNamespaceBoundaryIsCheckedFirst() {
        doThrow(new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, "no"))
                .when(access).assertAccessible("c1", "ns1");

        assertThatThrownBy(() -> svc.retryWorkspaces("c1", "ns1", "t1"))
                .isInstanceOf(CloudPlatformException.class);
    }
}

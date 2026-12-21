package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformAppCopyMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformAppCopy;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformApplication;
import com.coding.platformapi.models.AppCopyRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class AppCopyServiceTest {
    private final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    private final PlatformAppReleaseMapper releases = mock(PlatformAppReleaseMapper.class);
    private final PlatformAppServiceMapper services = mock(PlatformAppServiceMapper.class);
    private final PlatformAppCopyMapper copies = mock(PlatformAppCopyMapper.class);
    private final AppCopyBindings bindings = mock(AppCopyBindings.class);
    private final K8sClusterMapper clusters = mock(K8sClusterMapper.class);
    private final AppCopyService copy = new AppCopyService(apps, releases, services, copies, bindings,
            new AppControlPlaneGuard(mock(AuthContext.class), clusters));
    private final AppCopyRequest request = new AppCopyRequest("test", "tenant", 2, "cluster-b", "production", "store", "retry-123");
    private final PlatformApplication source = new PlatformApplication();
    private final PlatformAppRelease release = new PlatformAppRelease();

    @BeforeEach
    void sourceHasTwoReleasedVersions() {
        source.setId("test");
        source.setTenantId("tenant");
        source.setStatus("READY");
        source.setLiveReleaseNo(2);
        when(apps.selectByIdForUpdate("test")).thenReturn(source);
        when(apps.selectAccessibleById("test", "tenant")).thenReturn(source);
        when(copies.lockTargetAllocation("tenant", "cluster-b", "production")).thenReturn("allocation");
        release.setStatus("DEPLOYED");
        release.setType("NORMAL");
        release.setSnapshotJson("{\"services\":{\"api\":{\"imageTag\":\"v2\"}}}");
        when(releases.selectByNo("test", 2)).thenReturn(release);
    }

    @Test
    void copyRejectsAnExpiredSourceEvenWhenTargetIsAvailable() {
        when(apps.selectAccessibleById("test", "tenant")).thenReturn(null);
        assertThatThrownBy(() -> copy.create(request, "tenant", "alice")).hasMessageContaining("来源应用");
        verifyNoInteractions(services, releases, bindings);
    }

    @Test
    void copyChecksTheTargetClustersCurrentPolicyBeforeCreatingTheDraft() {
        source.setClusterId("cluster-a");
        when(clusters.selectAllowTenantControlPlaneScheduling("cluster-a")).thenReturn(true);
        when(bindings.prepare(any())).thenReturn(new AppCopyBindings.Prepared(
                Map.of("api", Map.of("tolerations", List.of(Map.of("operator", "Exists")))), Map.of(), "{}"));
        assertThatThrownBy(() -> copy.create(request, "tenant", "alice"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("api");
        verify(clusters).selectAllowTenantControlPlaneScheduling("cluster-b");
        verify(apps, never()).insert(any());
        verifyNoInteractions(services);
    }

    @Test
    void sourceTenantMustMatchAndTargetAllocationMustBeActive() {
        assertThatThrownBy(() -> copy.create(request, "another", "alice"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("租户");
        when(copies.lockTargetAllocation("tenant", "cluster-b", "production")).thenReturn(null);
        assertThatThrownBy(() -> copy.create(request, "tenant", "alice"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("命名空间");
        verifyNoInteractions(services, releases, bindings);
    }

    @Test
    void movedLivePointerOfflineAndCanarySnapshotsHaveSpecificErrors() {
        source.setLiveReleaseNo(3);
        assertThatThrownBy(() -> copy.create(request, "tenant", "alice")).hasMessageContaining("重新核对");
        source.setLiveReleaseNo(2);
        source.setStatus("OFFLINE");
        assertThatThrownBy(() -> copy.create(request, "tenant", "alice")).hasMessageContaining("下线");
        source.setStatus("READY");
        release.setSnapshotJson("{\"services\":{\"api\":{\"canary\":{}}}}");
        assertThatThrownBy(() -> copy.create(request, "tenant", "alice")).hasMessageContaining("灰度");
        verifyNoInteractions(services, bindings);
    }

    @Test
    void replayAfterLiveChangesReturnsOriginalTargetAndRejectsDifferentPayload() {
        PlatformAppCopy prior = new PlatformAppCopy();
        prior.setTargetAppId("draft");
        prior.setSourceReleaseNo(2);
        when(copies.selectByRequest("test", "retry-123")).thenReturn(prior);
        PlatformApplication draft = new PlatformApplication();
        draft.setId("draft");
        draft.setTenantId("tenant");
        draft.setClusterId("cluster-b");
        draft.setNamespace("production");
        draft.setName("store");
        when(apps.selectById("draft")).thenReturn(draft);
        when(apps.selectAccessibleById("draft", "tenant")).thenReturn(draft);
        source.setLiveReleaseNo(3);
        assertThat(copy.create(request, "tenant", "alice").getId()).isEqualTo("draft");
        AppCopyRequest different = new AppCopyRequest("test", "tenant", 2, "cluster-b", "production", "other", "retry-123");
        assertThatThrownBy(() -> copy.create(different, "tenant", "alice")).hasMessageContaining("请求");
        verifyNoInteractions(releases, services, bindings);
    }
}

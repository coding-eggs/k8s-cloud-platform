package com.coding.k8sserver.components.install;

import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedUninstall;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 用独立的测试生命周期核对多发布顺序及中断，不为生产组件增加卸载能力。 */
class ComponentUninstallerTest {
    private final HelmRunner helm = mock();
    private final KubernetesClientFactory factory = mock();
    private final ComponentAuthorization auth = mock();
    private final ComponentLifecycle lifecycle = mock();
    private final ComponentUninstaller uninstaller = new ComponentUninstaller(helm, factory, auth, lifecycle);
    private final ComponentUninstallTarget app = new ComponentUninstallTarget("ns", "app", "app", "1");
    private final ComponentUninstallTarget base = new ComponentUninstallTarget("ns", "base", "base", "1");
    private final ComponentUninstallTarget last = new ComponentUninstallTarget("ns", "last", "last", "1");

    private ComponentInstallRequestDTO request() {
        ComponentInstallRequestDTO request = new ComponentInstallRequestDTO();
        request.setClusterId("c1");
        request.setComponentCode("sample");
        request.setAction("UNINSTALL");
        List<ComponentUninstallTarget> targets = List.of(app, base, last);
        when(lifecycle.uninstallTargets()).thenReturn(targets);
        when(factory.adminKubeconfig("c1")).thenReturn("kc");
        for (ComponentUninstallTarget target : targets) {
            ManagedUninstall release = mock();
            when(release.revision()).thenReturn("v1");
            when(release.uninstall(any())).thenAnswer(call -> call.<Supplier<HelmResult>>getArgument(0).get());
            when(lifecycle.openUninstall(request, target)).thenReturn(release);
        }
        request.setReleases(targets.stream().map(r -> r.spec(Map.of())).toList());
        String revision = uninstaller.inspect(request).revision();
        request.setReleases(targets.stream().map(r -> r.spec(
                Map.of("confirmRelease", "app", "uninstallRevision", revision))).toList());
        return request;
    }

    @Test
    void connectionRotationCannotSendHelmToAnotherCluster() {
        when(factory.enabledConnectionRevision("c1")).thenReturn(8L);
        ComponentInstallRequestDTO request = request();
        when(factory.enabledConnectionRevision("c1")).thenReturn(9L);
        assertThat(uninstaller.execute(request).getReleases()).extracting(ReleaseStatusDTO::getStatus)
                .containsOnly("SKIPPED");
        verify(factory, never()).adminKubeconfig(any());

        // 现场客户端核对完后、Helm 凭据读取期间连接再次变化。
        when(factory.enabledConnectionRevision("c1")).thenReturn(8L, 9L);
        assertThat(uninstaller.execute(request).getReleases()).extracting(ReleaseStatusDTO::getStatus)
                .containsOnly("SKIPPED");
        verifyNoInteractions(helm);
    }

    @Test
    void fullBatchMustMatchBeforeAnyReleaseCanBeRemoved() {
        ComponentInstallRequestDTO request = request();
        verifyNoInteractions(helm);
        verify(factory, never()).adminKubeconfig(any());
        when(lifecycle.openUninstall(request, last).revision()).thenReturn("v2");
        ComponentInstallResultDTO result = uninstaller.execute(request);

        assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus)
                .containsExactly("SKIPPED", "SKIPPED", "SKIPPED");
        verifyNoInteractions(helm);
        verify(factory, never()).adminKubeconfig(any());
    }

    @Test
    void partialFailureStopsTheBatchAndRetryRequiresFreshChecks() {
        ComponentInstallRequestDTO request = request();
        when(helm.uninstall("kc", "app", "ns")).thenReturn(new HelmResult(true, 0, "removed"));
        when(helm.uninstall("kc", "base", "ns")).thenReturn(new HelmResult(false, 1, "private-details"));

        ComponentInstallResultDTO result = uninstaller.execute(request);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus)
                .containsExactly("SUCCESS", "FAILED", "SKIPPED");
        assertThat(result.getMessage()).doesNotContain("private-details");
        InOrder ordered = inOrder(helm);
        ordered.verify(helm).uninstall("kc", "app", "ns");
        ordered.verify(helm).uninstall("kc", "base", "ns");
        ordered.verifyNoMoreInteractions();
        when(lifecycle.openUninstall(request, app).revision()).thenReturn("v2");
        assertThat(uninstaller.execute(request).getReleases()).extracting(ReleaseStatusDTO::getStatus)
                .containsOnly("SKIPPED");
        verify(helm).uninstall("kc", "app", "ns");
    }

    @Test
    void crossNamespaceAliasesAndInstallArgumentsCannotBePassedToUninstall() {
        ComponentInstallRequestDTO request = request();
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        spec.setImageRegistryHost("unexpected");
        assertThatThrownBy(() -> uninstaller.inspect(request)).hasMessageContaining("固定");
        ComponentUninstallTarget alias = new ComponentUninstallTarget("other", "app", "app", "1");
        when(lifecycle.uninstallTargets()).thenReturn(List.of(app, alias));
        request.setReleases(List.of(app.spec(Map.of()), alias.spec(Map.of())));
        assertThatThrownBy(() -> uninstaller.inspect(request)).hasMessageContaining("固定");
        verifyNoInteractions(helm);
    }

    @Test
    void cannotReplaceOrReorderFixedReleasesOrInjectManifests() {
        ComponentInstallRequestDTO request = request();
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        spec.setApplyMode(ReleaseInstallSpecDTO.APPLY_SERVER_SIDE);
        assertThatThrownBy(() -> uninstaller.inspect(request)).hasMessageContaining("固定");
        request.setReleases(List.of(base.spec(Map.of()), app.spec(Map.of()), last.spec(Map.of())));
        assertThatThrownBy(() -> uninstaller.execute(request)).hasMessageContaining("固定");
        request.setReleases(List.of(app.spec(Map.of()), app.spec(Map.of())));
        assertThatThrownBy(() -> uninstaller.inspect(request)).hasMessageContaining("固定");
        verifyNoInteractions(helm);
    }
}

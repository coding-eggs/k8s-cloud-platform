package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** Tekton 重放时跳过已完成的 CRD 引导，避免首遍覆盖已有的 TektonConfig。 */
@Component("tekton")
@RequiredArgsConstructor
public final class TektonLifecycle implements ComponentLifecycle {
    private final KubernetesClientFactory clientFactory;

    @Override
    public List<ComponentUninstallTarget> uninstallTargets() {
        return List.of(ComponentReleases.TEKTON);
    }

    @Override
    public ManagedUninstall openUninstall(ComponentInstallRequestDTO request, ComponentUninstallTarget target) {
        // 两遍安装只有一个发布，先让在线控制器收尾，再交给 Helm 移除 Operator。
        return new ConditionalUninstall(clientFactory, request, target, "tekton-operator", TektonUninstall::check);
    }

    @Override
    public boolean isBootstrap(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO release) {
        // 首尾必须为同名的 Tekton Operator，且末次包含 TektonConfig 等自定义对象。
        return OperatorBootstrap.matches("tekton-operator", request, release);
    }
}

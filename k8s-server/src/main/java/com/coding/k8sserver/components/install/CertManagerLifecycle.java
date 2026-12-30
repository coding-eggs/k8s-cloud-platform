package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.k8score.factory.KubernetesClientFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** CertManager 沿用标准 Helm 安装。每次卸载独立读取发布及其使用者。 */
@Component("cert-manager")
@RequiredArgsConstructor
public final class CertManagerLifecycle implements ComponentLifecycle {
    private final KubernetesClientFactory clientFactory;

    @Override
    public List<ComponentUninstallTarget> uninstallTargets() {
        return List.of(ComponentReleases.CERT_MANAGER);
    }

    @Override
    public ManagedUninstall openUninstall(ComponentInstallRequestDTO request, ComponentUninstallTarget target) {
        // 只使用已通过管理员和固定发布校验的目标，申请时与执行时不共享现场快照。
        return new ConditionalUninstall(clientFactory, request, target, "cert-manager", CertManagerUninstall::check);
    }
}

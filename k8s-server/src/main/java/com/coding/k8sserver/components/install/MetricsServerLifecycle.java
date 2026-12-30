package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.MetricsServerPlan;
import com.coding.k8score.factory.KubernetesClientFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

/** metrics-server 安装沿用标准 Helm 流程，卸载单独校验资源指标服务和集群内 HPA。 */
@Component(MetricsServerPlan.NAME)
@RequiredArgsConstructor
public final class MetricsServerLifecycle implements ComponentLifecycle {
    private final KubernetesClientFactory clientFactory;

    @Override
    public List<ComponentUninstallTarget> uninstallTargets() {
        return List.of(MetricsServerPlan.UNINSTALL_TARGET);
    }

    @Override
    public ManagedUninstall openUninstall(ComponentInstallRequestDTO request, ComponentUninstallTarget target) {
        String cluster = request.getClusterId();
        // 只有通过公共流程的管理员和固定目标校验后才能读取全局 HPA，检查结果只属于本次请求。
        return new MetricsServerUninstall(clientFactory.getAdminClient(cluster), cluster);
    }
}

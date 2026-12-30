package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.CalicoHostEndpoints;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;

/** 只在安装或明确编辑 Calico 节点防护配置时准备变更，Helm 成功后才写回。 */
@Component("calico")
@RequiredArgsConstructor
public final class CalicoLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    @Override
    public Runnable beforeInstall(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO release,
                                  Path chartDir) throws IOException {
        ComponentAction action = request.actionType();
        // 升级时未提交开关就沿用现状，首次安装则需检查默认设置。
        if (!"tigera-operator".equals(release.getChartCode())
                || (action != ComponentAction.INSTALL && release.getCalicoHostEndpointAutoCreate() == null)) {
            return () -> {};
        }
        // 用当前版本和资源归属校验本次开关，只有通过检查的变更才能在 Helm 成功后执行。
        Optional<CalicoHostEndpoints> endpoints = CalicoHostEndpoints.prepare(
                clientFactory.getAdminClient(request.getClusterId()), chartDir, action, release);
        // 仅返回待执行的写入，安装器会在 Helm 失败时跳过它。
        return () -> endpoints.ifPresent(CalicoHostEndpoints::apply);
    }

    /** 查询目标集群中 Calico 节点防护开关和资源版本。 */
    public CalicoHostEndpointStatusDTO status(String clusterId) {
        // 用目标集群的资源归属和当前配置判断开关是否允许编辑。
        return CalicoHostEndpoints.status(clientFactory.getAdminClient(clusterId));
    }
}

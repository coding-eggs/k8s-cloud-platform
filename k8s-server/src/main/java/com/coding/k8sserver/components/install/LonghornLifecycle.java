package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

import static com.coding.common.models.k8s.dto.LonghornPlan.NS;
import static com.coding.common.models.k8s.dto.LonghornPlan.RELEASE;
import static com.coding.common.models.k8s.dto.LonghornPlan.VERSION;
import static com.coding.common.models.k8s.dto.LonghornPlan.reject;

/**
 * Longhorn 的组件入口，负责保留标识校验、独立预检和创建单次发布对象。
 * 单例只持有客户端工厂，磁盘计划与节点标记补偿信息不能跨请求复用。
 */
@Component("longhorn")
@RequiredArgsConstructor
public final class LonghornLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    /** 核对 Longhorn 专用的 Chart 和发布名，拒绝其他组件冒用。 */
    static boolean matches(ComponentInstallRequestDTO request) {
        boolean longhorn = "longhorn".equals(request.getComponentCode());
        ComponentAction action = request.actionType();
        // 独立核对执行面允许的动作，不能仅凭 API 下发的组件编码执行卸载。
        boolean supported = action == ComponentAction.INSTALL || action == ComponentAction.UPGRADE
                || action == ComponentAction.UNINSTALL;
        for (ReleaseInstallSpecDTO spec : request.getReleases()) {
            if (!longhorn && !"longhorn".equals(spec.getChartCode()) && !RELEASE.equals(spec.getReleaseName())) {
                continue;
            }
            if (!longhorn || request.getReleases().size() != 1 || !"longhorn".equals(spec.getChartCode())
                    || !RELEASE.equals(spec.getReleaseName()) || !NS.equals(spec.getNamespace())
                    || !VERSION.equals(spec.getChartVersion()) || spec.getApplyMode() != null || !supported) {
                reject("Longhorn 仅支持平台固定的 Chart、命名空间和 release");
            }
        }
        return longhorn;
    }

    @Override
    public List<ComponentUninstallTarget> uninstallTargets() {
        return List.of(LonghornPlan.UNINSTALL_TARGET);
    }

    @Override
    public ManagedUninstall openUninstall(ComponentInstallRequestDTO request, ComponentUninstallTarget target) {
        // 公共流程只接受上面声明的发布。预检和执行分别从集群重读版本，不跨请求缓存。
        return new LonghornManagedRelease(clientFactory.getAdminClient(request.getClusterId()), request);
    }

    /** 安装或升级时重新读取集群状态，核对管理资源和磁盘计划。 */
    @Override
    public ManagedRelease openRelease(ComponentInstallRequestDTO request) {
        // 权限复核后才读取管理客户端，构造期间校验归属和磁盘计划。
        return new LonghornManagedRelease(clientFactory.getAdminClient(request.getClusterId()), request);
    }

    /**
     * 在目标集群运行临时检查 Pod，不建立发布或写入节点标记。
     *
     * @param request 已校验集群访问范围的预检请求，包含磁盘计划和镜像来源
     * @return 按计划中节点顺序汇总的检查结果
     */
    public LonghornPlan.Report inspect(LonghornPlan.Probe request) {
        KubernetesClient client = clientFactory.getAdminClient(request.clusterId());
        // 每次检查只核对一次发布历史。卸载后即使节点还保留标记，也必须按新盘检查。
        boolean managed = LonghornManagedRelease.managedRevision(client, request.clusterId(), false) != null;
        // 在目标集群运行磁盘检查，使用调用方选定的仓库拉取检查镜像。
        return LonghornPreflight.inspect(client, request.plan(), request.host(), request.project(), managed);
    }
}

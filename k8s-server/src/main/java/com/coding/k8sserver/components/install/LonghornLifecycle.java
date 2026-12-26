package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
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

    /** 对所有组件核对保留的 Chart、发布名和卸载动作，拒绝跨组件使用。 */
    static boolean matches(ComponentInstallRequestDTO request) {
        boolean longhorn = "longhorn".equals(request.getComponentCode());
        for (ReleaseInstallSpecDTO spec : request.getReleases()) {
            if (!longhorn && !"longhorn".equals(spec.getChartCode()) && !RELEASE.equals(spec.getReleaseName())
                    && !"UNINSTALL".equals(request.getAction())) {
                continue;
            }
            if (!longhorn || request.getReleases().size() != 1 || !"longhorn".equals(spec.getChartCode())
                    || !RELEASE.equals(spec.getReleaseName()) || !NS.equals(spec.getNamespace())
                    || !VERSION.equals(spec.getChartVersion()) || spec.getApplyMode() != null
                    || !List.of("INSTALL", "UPGRADE", "UNINSTALL").contains(request.getAction())) {
                reject("Longhorn 仅支持平台固定的 Chart、命名空间和 release");
            }
        }
        return longhorn;
    }

    /** 每条发布在授权通过后重新读取集群状态，卸载也要检查资源归属。 */
    @Override
    public ManagedRelease openRelease(ComponentInstallRequestDTO request) {
        // 权限复核后才读取管理客户端，构造期间按操作类型检查资源归属、卸载确认或磁盘计划。
        return new LonghornManagedRelease(clientFactory.getAdminClient(request.getClusterId()), request);
    }

    /**
     * 在目标集群运行临时检查 Pod，不建立发布或写入节点标记。
     *
     * @param request 已校验集群访问范围的预检请求，包含磁盘计划和镜像来源
     * @return 按计划中节点顺序汇总的检查结果
     */
    public LonghornPlan.Report inspect(LonghornPlan.Probe request) {
        // 在目标集群运行磁盘检查，使用调用方选定的仓库拉取检查镜像。
        return LonghornPreflight.inspect(clientFactory.getAdminClient(request.clusterId()),
                request.plan(), request.host(), request.project());
    }
}

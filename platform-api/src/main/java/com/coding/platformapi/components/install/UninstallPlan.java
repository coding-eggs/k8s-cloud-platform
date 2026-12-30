package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 组件处理器按实际卸载顺序声明目标及影响，不能从客户端提交的发布列表推断。
 *
 * @param targets 需要卸载的固定发布，首项名称用于确认
 * @param impact 删除范围及业务影响
 * @param retained 不清理的数据和共享资源
 */
public record UninstallPlan(List<ComponentUninstallTarget> targets, String impact, String retained) {
    public UninstallPlan {
        targets = List.copyOf(targets);
    }

    /** 用户需输入的完整目标名，执行面按相同的固定清单独立核对。 */
    public String confirmRelease() {
        return targets.getFirst().releaseName();
    }

    /**
     * 核对配方与卸载清单。同一 Helm 发布可分阶段安装，卸载只执行一次。
     *
     * @param recipe 当前集群画像的安装配方
     * @throws CloudPlatformException 有单独下发的清单、遗漏发布、错误版本或重复卸载目标
     */
    public void validate(ComponentRecipe recipe) {
        Set<ComponentUninstallTarget> installed = new HashSet<>();
        for (ReleaseSpec spec : recipe.releases()) {
            if (spec.applyMode() != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "组件含独立下发的清单，未确认归属前不能卸载");
            }
            installed.add(new ComponentUninstallTarget(spec.namespace(), spec.releaseName(),
                    spec.chartCode(), spec.chartVersion()));
        }
        // 操作历史和执行明细只按发布名记录，跨命名空间的同名目标也无法区分。
        long names = targets.stream().map(ComponentUninstallTarget::releaseName).distinct().count();
        if (targets.isEmpty() || names != targets.size() || !installed.equals(new HashSet<>(targets))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "组件卸载目标与配方的固定发布不符");
        }
    }
}

package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.dto.MetricsServerPlan;
import com.coding.platformapi.components.ComponentRecipe;
import org.springframework.stereotype.Component;

import java.util.List;

/** metrics-server 沿用标准 Chart 表单，仅卸载时声明固定发布及资源指标的影响范围。 */
@Component(MetricsServerPlan.NAME)
public final class MetricsServerInstallHandler implements ComponentInstallHandler {

    @Override
    public Prepared prepareInputs(InstallForm form) {
        return Prepared.NONE;
    }

    @Override
    public UninstallPlan uninstallPlan(ComponentRecipe recipe) {
        return new UninstallPlan(List.of(MetricsServerPlan.UNINSTALL_TARGET),
                "卸载 metrics-server 及其权限资源，移除 metrics.k8s.io 服务。kubectl top 将无法获取资源指标。"
                        + "请先迁移依赖资源指标的 HPA，卸载期间暂停创建或修改这类 HPA。",
                "保留业务工作负载和 HPA，不删除自定义或外部指标服务。");
    }
}

package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.platformapi.components.ComponentRecipe;
import org.springframework.stereotype.Component;

import java.util.List;

/** 证书组件沿用标准 Chart 安装。卸载会停止签发、续期与 CA 注入。 */
@Component("cert-manager")
public final class CertManagerInstallHandler implements ComponentInstallHandler {
    @Override
    public Prepared prepareInputs(InstallForm form) {
        return Prepared.NONE;
    }

    @Override
    public UninstallPlan uninstallPlan(ComponentRecipe recipe) {
        return new UninstallPlan(List.of(ComponentReleases.CERT_MANAGER),
                "卸载 cert-manager 控制器、签发服务和 webhook。卸载期间请暂停创建证书、签发机构及自动签发配置。",
                "保留证书和 ACME 的 6 个 CRD、命名空间和既有证书 Secret。卸载后无法自动续期。");
    }
}

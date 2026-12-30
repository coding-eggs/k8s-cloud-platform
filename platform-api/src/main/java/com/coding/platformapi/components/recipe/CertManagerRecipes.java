package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;
import java.util.Map;

/** cert-manager 的固定发布与证书资源定义保留策略。 */
public final class CertManagerRecipes {
    private CertManagerRecipes() {
    }

    /** 两种画像都支持条件卸载，执行时仍须确认 OTel 等使用者已解除依赖。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, CERT_MANAGER_RELEASES)
                .supportedActions(ComponentRecipe.STANDARD_WITH_UNINSTALL)
                .build());
    }

    private static final List<ReleaseSpec> CERT_MANAGER_RELEASES = List.of(new ReleaseSpec(
            "platform-cert-manager", "cert-manager", "cert-manager", "v1.21.2",
            // 🔒 CRD 必须跟着 chart 走且卸载保留：否则升级/卸载会删掉全部证书对象
            Map.of("crds", Map.of("enabled", true, "keep", true)), Map.of())
            .asPrimary().withAppVersion("v1.21.2"));
}

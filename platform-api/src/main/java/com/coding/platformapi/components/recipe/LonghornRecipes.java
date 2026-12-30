package com.coding.platformapi.components.recipe;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Longhorn 两种集群共用固定发布，存储参数由安装处理器单独校验。 */
public final class LonghornRecipes {
    private LonghornRecipes() {
    }

    /** Longhorn 可安装、升级和条件卸载，不接受编辑及复用。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, LONGHORN_RELEASES)
                .supportedActions(Set.of(ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.UNINSTALL))
                .build());
    }

    private static final List<ReleaseSpec> LONGHORN_RELEASES = List.of(
            new ReleaseSpec(LonghornPlan.RELEASE, LonghornPlan.NS, "longhorn", LonghornPlan.VERSION,
                    Map.of(), Map.of()).withAppVersion("v" + LonghornPlan.VERSION).asPrimary());
}

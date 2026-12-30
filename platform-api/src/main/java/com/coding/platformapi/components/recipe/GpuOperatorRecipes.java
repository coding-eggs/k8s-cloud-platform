package com.coding.platformapi.components.recipe;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.coding.platformapi.components.recipe.RecipeDefinition.field;

/** GPU Operator 的整卡资源安装配置与宿主机复用选项。 */
public final class GpuOperatorRecipes {
    private GpuOperatorRecipes() {
    }

    /** 允许复用已有环境，不开放编辑或卸载驱动。 */
    public static RecipeDefinition definition() {
        Set<ComponentAction> actions = Set.of(ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.REUSE);
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, GPU_RELEASES)
                        .supportedActions(actions)
                        .build(),
                field("driver.enabled", "由 Operator 部署驱动", "其他配置"),
                field("nfd.enabled", "安装节点特征发现（NFD）", "其他配置"));
    }

    private static final List<ReleaseSpec> GPU_RELEASES = List.of(new ReleaseSpec(
            "platform-gpu-operator", "gpu-operator", "gpu-operator", "v26.7.3",
            Map.of("clusterPolicy", Map.of("deployCR", false), "gpuCluster", Map.of("deployCR", true),
                    "draDriver", Map.of("computeDomains", Map.of("enabled", false)),
                    "driver", Map.of("nvidiaDriverCRD", Map.of("enabled", true, "deployDefaultCR", true)),
                    "operator", Map.of("upgradeCRD", true)),
            Map.of("driver.enabled", true, "nfd.enabled", true))
            .withAppVersion("v26.7.3").asPrimary());
}

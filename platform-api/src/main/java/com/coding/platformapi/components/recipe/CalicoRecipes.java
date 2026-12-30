package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;
import java.util.Map;

/** Calico 网络组件，按 CRD 和 Operator 的顺序下发。 */
public final class CalicoRecipes {
    private CalicoRecipes() {
    }

    /** 网络表单提供 Pod 网段和封装方式，平台不提供卸载。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, CALICO_RELEASES)
                .supportedActions(ComponentRecipe.STANDARD_ACTIONS)
                .calicoNetwork(true)
                .build());
    }

    /**
     * Operator 与 Installation 共用一个发布。单独升级 Operator 会移除 Installation，影响集群网络。
     * 安装处理器从本次请求或历史表单取得 Pod CIDR 和封装方式，任一缺失即拒绝下发。
     * 当前配方关闭 Calico API Server、Goldmane 和 Whisker。
     */
    private static final List<ReleaseSpec> CALICO_RELEASES = List.of(
            // Operator Chart 不含 CRD，必须先注册类型才能渲染含 Installation 的发布。
            // CRD Chart 超过 Helm 发布 Secret 的容量上限，渲染后用 Server-Side Apply 下发。
            // 这一步不创建 Helm 发布，后面的 Operator 仍按普通 Helm 发布处理。
            new ReleaseSpec("platform-calico-crds", "tigera-operator", "projectcalico-crds", "v3.33.0",
                    Map.of(), Map.of()).withAppVersion("v3.33.0")
                    .withApplyMode(ReleaseSpec.APPLY_SERVER_SIDE),
            new ReleaseSpec("platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                    Map.of(
                            "installation", Map.of(
                                    "enabled", true,
                                    "calicoNetwork", Map.of(
                                            "ipPools", List.of(Map.of(
                                                    "cidr", "${calico.podCidr}",
                                                    "encapsulation", "${calico.encapsulation}")))),
                            "apiServer", Map.of("enabled", false),
                            "goldmane", Map.of("enabled", false),
                            "whisker", Map.of("enabled", false)),
                    Map.of()).asPrimary().withAppVersion("v3.33.0"));
}

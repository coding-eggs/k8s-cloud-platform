package com.coding.platformapi.components.recipe;

import com.coding.common.models.k8s.dto.MetricsServerPlan;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.recipe.RecipeDefinition.field;

/** 资源指标服务的发布与副本数表单。 */
public final class MetricsServerRecipes {
    private MetricsServerRecipes() {
    }

    /** 业务和管理集群都允许预检卸载，执行前另外检查依赖资源指标的 HPA。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, METRICS_SERVER_RELEASES)
                        .supportedActions(ComponentRecipe.STANDARD_WITH_UNINSTALL)
                        .build(),
                field("replicas", "副本数", "基础配置"));
    }

    private static final List<ReleaseSpec> METRICS_SERVER_RELEASES = List.of(new ReleaseSpec(
            MetricsServerPlan.RELEASE, MetricsServerPlan.NS, MetricsServerPlan.NAME, MetricsServerPlan.VERSION,
            // 🔒 契约值
            //  - args：自签 kubelet 证书的集群不加这个参数，metrics-server 永远 NotReady
            //  - defaultArgs：显式钉住（不依赖 chart 默认值漂移）——优先 InternalIP
            //  - fullnameOverride：官方 chart 默认用 release 名做 fullname（= platform-metrics-server），
            //    而组件探测认的是 deployment `metrics-server` —— 固定名字，探测与安装才对得上
            Map.of("args", List.of("--kubelet-insecure-tls"),
                    "defaultArgs", List.of(
                            "--cert-dir=/tmp",
                            "--kubelet-preferred-address-types=InternalIP",
                            "--kubelet-use-node-status-port",
                            "--metric-resolution=15s"),
                    "fullnameOverride", MetricsServerPlan.NAME),
            // ⚙️ 可编辑默认值
            Map.of("replicas", 1)).asPrimary().withAppVersion("0.9.0"));
}

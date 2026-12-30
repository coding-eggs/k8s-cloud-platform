package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;
import java.util.Map;

/** Tekton Operator 引导、流水线配置和安装规格选择。 */
public final class TektonRecipes {
    private TektonRecipes() {
    }

    /** 两个阶段共用同一发布，先安装资源定义和 Operator，再下发所选规格的 TektonConfig。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, TEKTON_RELEASES)
                .supportedActions(ComponentRecipe.STANDARD_WITH_UNINSTALL)
                .tektonProfile(true)
                .build());
    }

    // 两步安装和健康检查共用 Chart 的资源名。Helm release 另带 platform- 前缀。
    public static final String TEKTON_OPERATOR_FULLNAME = "tekton-operator";

    /**
     * Tekton profile 的可选值与默认值（operator 官方语义，v0.81.2 文档）：
     * {@code lite} = 只有 TektonPipeline；{@code basic} = + Trigger / Result / Chain；
     * {@code all} = basic + Dashboard（K8s）。安装表单里可改。
     */
    public static final List<String> TEKTON_PROFILES = List.of("lite", "basic", "all");
    public static final String DEFAULT_TEKTON_PROFILE = "all";

    /**
     * 配额命名空间里 Tekton 的默认资源。Tekton 自己的容器（place-scripts / prepare /
     * working-dir-initializer）和没写资源的 step 容器默认不带 requests/limits，
     * 会被 ResourceQuota 直接拒（"must specify limits.cpu for: place-scripts, prepare, step-clone"）。
     *
     * <p>开关只能落在 Tekton Pipelines 的 config-defaults ConfigMap 上（operator 0.81.2 的
     * TektonConfig 没有独立字段），通过 {@code spec.pipeline.options.configMaps} 注入：
     * <ul>
     *   <li>{@code default:} —— 覆盖所有"没写资源"的 init/普通容器；</li>
     *   <li>四个内部容器再显式列一遍（官方文档推荐，named entry 优先于 default）。</li>
     * </ul>
     * 取值保守（requests 100m/128Mi，limits 500m/512Mi）：要能塞进常见的 requests.cpu=2 配额。
     */
    private static final String TEKTON_DEFAULT_RESOURCES = """
            default:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            prepare:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            place-scripts:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            working-dir-initializer:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            sidecar-tekton-log-results:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            """;

    /**
     * Tekton 由 operator 安装，契约值落在 TektonConfig 上（通过官方 chart 自带的 {@code extraObjects} 下发）：
     * <ul>
     *   <li>{@code coschedule: pipelineruns} —— **构建缓存的硬前提**：一个 TaskRun 要再挂一块长期
     *       PVC workspace，而 {@code workspaces}（Tekton 默认）下**不允许**一个 TaskRun 挂两个 PVC
     *       类 workspace，会直接被 {@code MarkResourceFailed}（ValidateOnlyOnePVCIsUsed）。
     *       1.15.x 的合法值：workspaces / pipelineruns / isolate-pipelinerun / disabled</li>
     *   <li>{@code options.configMaps['config-defaults']} —— 默认容器资源（见
     *       {@link #TEKTON_DEFAULT_RESOURCES}）；不写它，配额命名空间里 TaskRun 直接被拒。
     *       ⚠️ 不要写 {@code default-container-resource-requirements} 到 spec.pipeline 直属：
     *       0.81.2 的 CRD 没有这个字段，SSA 严格校验会拒。</li>
     *   <li>{@code profile: ${tekton.profile}} —— **安装表单里选**（lite / basic / all，默认 all）；
     *       占位符不能解析为空，否则装出的 Tekton 缺组件而 helm 显示成功</li>
     *   <li>{@code targetNamespace: tekton-pipelines} —— 探测判据就在这个命名空间</li>
     * </ul>
     */
    private static final Map<String, Object> TEKTON_CONFIG = Map.of(
            "apiVersion", "operator.tekton.dev/v1alpha1",
            "kind", "TektonConfig",
            "metadata", Map.of("name", "config"),
            "spec", Map.of(
                    "profile", "${tekton.profile}",
                    "targetNamespace", "tekton-pipelines",
                    // 关掉两个 pruner（`pruner` = 老的 job pruner，`tektonpruner` = 新的事件式）：
                    // 老的那个镜像在 chart 里 tag 字段写的是 **digest**（sha256:…），Harbor 复制规则
                    // 只能按 tag 过滤，digest 永远搬不过来 → CronJob 一直拉不到镜像（2026-11-17 查实：
                    // 仓库 103 个 tag 里没有那个 digest）。保留期本来也由平台自己管
                    // （PipelineArchiveService 归档 + 孤儿 run 对账），让 tekton 删反而会跟归档打架。
                    "pruner", Map.of("disabled", true),
                    "tektonpruner", Map.of("disabled", true),
                    "pipeline", Map.of(
                            "coschedule", "pipelineruns",
                            "options", Map.of(
                                    "configMaps", Map.of(
                                            "config-defaults", Map.of(
                                                    "data", Map.of(
                                                            "default-container-resource-requirements",
                                                            TEKTON_DEFAULT_RESOURCES)))))));

    /**
     * Tekton 是一个组件：官方 **operator chart** + TektonConfig。
     *
     * <p>⚠️ <b>同一个 release 跑两次</b>，不是笔误：
     * <ul>
     *   <li>这个 chart 的 CRD 在 {@code templates/kubernetes-crds.yaml}（由 {@code installCRDs} 控制，
     *       默认 false）—— 不开 {@code installCRDs}，TektonConfig 根本没有 CRD；</li>
     *   <li>而 TektonConfig 是 CR。Helm 在 **Build 阶段**就要把整份 manifest 映射成对象，
     *       那时 CRD 还没进集群，会报
     *       "no matches for kind TektonConfig ... ensure CRDs are installed first"。</li>
     * </ul>
     * 所以第一遍只装 CRD + operator（不含 extraObjects），第二遍再下发 TektonConfig ——
     * 第二遍启动新的 helm 进程，discovery 里已经有这些 CRD。
     * k8s-server 的多 release 执行是**顺序**的、失败即停，正好保证这个次序。
     */
    private static final Map<String, Object> TEKTON_CRD_VALUES = Map.of(
            "installCRDs", true,
            // operator 自己注册的 webhook 配置**硬编码** service `tekton-operator-webhook`
            // （官方默认 release 名）；我们的 release 带 platform- 前缀，不覆盖的话资源名对不上，
            // TektonConfig 会被 webhook 拒（service not found）。2026-10-18 实装踩到。
            "fullnameOverride", TEKTON_OPERATOR_FULLNAME,
            // TektonConfig 由平台下发：关掉 operator 的自动安装，否则两边抢同一个 config
            "operator", Map.of("autoInstallComponents", false));

    private static final Map<String, Object> TEKTON_FULL_VALUES = Map.of(
            "installCRDs", true,
            "fullnameOverride", TEKTON_OPERATOR_FULLNAME,
            "operator", Map.of("autoInstallComponents", false),
            "extraObjects", List.of(TEKTON_CONFIG));

    private static final List<ReleaseSpec> TEKTON_RELEASES = List.of(
            new ReleaseSpec("platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                    TEKTON_CRD_VALUES, Map.of()).asPrimary().withAppVersion("v0.81.2"),
            new ReleaseSpec("platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                    TEKTON_FULL_VALUES, Map.of()).withAppVersion("v0.81.2"));
}

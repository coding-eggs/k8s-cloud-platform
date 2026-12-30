package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.OtelRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.recipe.RecipeDefinition.BUSINESS;
import static com.coding.platformapi.components.recipe.RecipeDefinition.MANAGEMENT;
import static com.coding.platformapi.components.recipe.RecipeDefinition.field;
import static com.coding.platformapi.components.recipe.RecipeDefinition.resources;

/** OTel 采集栈的两阶段安装，以及管理集群附带的 Tempo。 */
public final class OtelOperatorRecipes {
    private OtelOperatorRecipes() {
    }

    /** 两种画像都依赖 cert-manager。只有业务集群允许卸载采集栈。 */
    public static RecipeDefinition definition() {
        // 业务集群使用外部追踪后端，表单不预填接收地址。
        OtelRecipe remote = OtelRecipe.builder().instrumentation(true).tempoRemoteWrite(true)
                .tempoEndpointDefault("").build();
        List<ReleaseSpec> remoteStages = List.of(OTEL_OPERATOR_PASS1, OTEL_OPERATOR_PASS2);
        ComponentRecipe business = ComponentRecipe.builder(BUSINESS, remoteStages)
                .requires(List.of("cert-manager"))
                .supportedActions(ComponentRecipe.STANDARD_WITH_UNINSTALL)
                .otel(remote)
                .build();

        // 管理集群先建 CRD，等 Tempo 就绪后再下发 Instrumentation 和 Collector。
        OtelRecipe local = OtelRecipe.builder().instrumentation(true).tempoRemoteWrite(true)
                .tempoInstall(true).tempoEndpointDefault("platform-tempo.monitor.svc:4317").build();
        List<ReleaseSpec> localStages = List.of(OTEL_OPERATOR_PASS1, TEMPO_RELEASE, OTEL_OPERATOR_PASS2);
        ComponentRecipe management = ComponentRecipe.builder(MANAGEMENT, localStages)
                .requires(List.of("cert-manager"))
                .supportedActions(ComponentRecipe.STANDARD_ACTIONS)
                .otel(local)
                .build();

        return RecipeDefinition.of(List.of(business, management),
                field("tempo.resources", "Tempo", "资源限制"),
                field("persistence.storageClassName", "存储类", "Tempo 存储（持久化）"),
                field("persistence.size", "容量", "Tempo 存储（持久化）"));
    }

    /**
     * OTel operator 两遍共用：第一遍装 CRD + operator，第二遍用 {@code extraObjects} 下发
     * Instrumentation / collector（CRD 是 templates，同一份 manifest 里会报
     * {@code no matches for kind ... ensure CRDs are installed first}，Tekton 也需要分阶段安装）。
     *
     * <p>collector 镜像固定 contrib：operator 默认的 {@code -k8s} 发行版不含 elasticsearch exporter。
     */
    private static final Map<String, Object> OTEL_OPERATOR_VALUES = Map.of(
            // 两个阶段都要把保留策略写入 Helm 的修订清单，避免卸载时删除 CRD 及所有命名空间的实例。
            "crds", Map.of("annotations", Map.of("helm.sh/resource-policy", "keep")),
            // 🔒 webhook 证书由 cert-manager 签发
            "admissionWebhooks", Map.of("certManager", Map.of("enabled", true)),
            "manager", Map.of("collectorImage", Map.of(
                    "repository", "ghcr.io/open-telemetry/opentelemetry-collector-releases/"
                            + "opentelemetry-collector-contrib",
                    "tag", "0.161.0")));

    private static final ReleaseSpec OTEL_OPERATOR_PASS1 = new ReleaseSpec(
            "platform-otel-operator", "opentelemetry-operator-system", "otel-operator", "0.126.0",
            OTEL_OPERATOR_VALUES, Map.of()).asPrimary().withAppVersion("0.161.0");

    private static final ReleaseSpec OTEL_OPERATOR_PASS2 = new ReleaseSpec(
            "platform-otel-operator", "opentelemetry-operator-system", "otel-operator", "0.126.0",
            OTEL_OPERATOR_VALUES, Map.of()).withAppVersion("0.161.0");

    /** Tempo 的可编辑默认值：资源 + 持久化（持久化只在首次安装时可选，见 README §3） */
    private static Map<String, Object> tempoEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tempo.resources", resources("200m", "512Mi", "1", "2Gi"));
        // ⚠️ 这两个是 StatefulSet 的 volumeClaimTemplates：K8s 不允许改既有 STS 的模板，
        //    所以只对新装生效；ComponentInstallService 对「已装实例上改动」会直接拒绝
        out.put("persistence.storageClassName", "nfs-client");
        out.put("persistence.size", "20Gi");
        return out;
    }

    /**
     * Tempo（traces 后端，仅管理集群）。
     *
     * <p>{@code preserveUnknownPlaceholders=true}：{@code ${MINIO_ACCESS_KEY}} /
     * {@code ${MINIO_SECRET_KEY}} 必须留到 Tempo 启动时由 {@code -config.expand-env=true} 展开，
     * 平台的 ValueTemplate 不能把它们当未知占位符拒掉。
     * bucket / endpoint 是平台占位符（表单值），由 ValueTemplate 解析。
     * ⚠️ 不写 {@code prefix}：Tempo 用独立桶（默认 {@code tempo}），block 直接落在桶根，
     *    不与 Thanos 的 {@code thanos} 桶/前缀混用。
     */
    private static final ReleaseSpec TEMPO_RELEASE = new ReleaseSpec(
            "platform-tempo", "monitor", "tempo", "3.2.0",
            Map.of(
                    "tempo", Map.of(
                            "storage", Map.of("trace", Map.of(
                                    "backend", "s3",
                                    "s3", Map.of(
                                            "bucket", "${tempo.minio.bucket}",
                                            "endpoint", "${tempo.minio.endpoint}",
                                            "access_key", "${MINIO_ACCESS_KEY}",
                                            "secret_key", "${MINIO_SECRET_KEY}"),
                                    "wal", Map.of("path", "/var/tempo/wal"))),
                            "extraArgs", Map.of("config.expand-env", "true"),
                            "extraEnvFrom", List.of(Map.of("secretRef",
                                    Map.of("name", "platform-tempo-objstore"))),
                            // 内网部署：不发 usage report；保留期由安装表单覆盖（默认 168h）
                            "reportingEnabled", false,
                            "retention", "168h"),
                    // 持久化的 storageClassName / size 在 editableValues（表单可改），这里只钉「要持久化」
                    "persistence", Map.of("enabled", true)),
            // 资源限制与持久化走 editableValues：契约值最后压，放这里用户才改得动
            tempoEditable(),
            true).withAppVersion("3.1.0");
}

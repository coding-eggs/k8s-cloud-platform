package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.recipe.RecipeDefinition.MANAGEMENT;
import static com.coding.platformapi.components.recipe.RecipeDefinition.field;
import static com.coding.platformapi.components.recipe.RecipeDefinition.resources;

/** 管理集群的 Harbor 镜像仓库、持久化空间和扫描选项。 */
public final class HarborRecipes {
    private HarborRecipes() {
    }

    /** 业务集群使用管理集群的镜像来源，不能在本地安装 Harbor。 */
    public static RecipeDefinition definition() {
        ComponentRecipe management = ComponentRecipe.builder(MANAGEMENT, HARBOR_RELEASES)
                .supportedActions(ComponentRecipe.STANDARD_ACTIONS)
                .harborRegistry(true)
                .build();
        return RecipeDefinition.of(List.of(management),
                field("persistence.persistentVolumeClaim.registry.storageClass", "镜像存储类", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.registry.size", "镜像存储容量", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.jobservice.jobLog.storageClass", "作业日志存储类", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.jobservice.jobLog.size", "作业日志容量", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.database.storageClass", "数据库存储类", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.database.size", "数据库容量", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.redis.storageClass", "Redis 存储类", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.redis.size", "Redis 容量", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.trivy.storageClass", "扫描器存储类", "存储（Harbor）"),
                field("persistence.persistentVolumeClaim.trivy.size", "扫描器容量", "存储（Harbor）"),
                field("trivy.enabled", "安装 Trivy 镜像扫描", "镜像扫描"));
    }

    /**
     * 只有 route 模式依赖 Istio，安装处理器根据本次表单检查 external-gateway。
     * 该模式把 core 和 portal 的 Service 挂到 Gateway，不部署 nginx。
     * loadBalancer 和 nodePort 不需要此依赖，因此配方没有统一声明 Istio。
     *
     * <p>管理口令与 secretKey 存在 platform-harbor-secrets，固定参数只引用 Secret 名称。
     */
    private static final List<ReleaseSpec> HARBOR_RELEASES = List.of(new ReleaseSpec(
            "platform-harbor", "harbor", "harbor", "1.19.4",
            harborContract(), harborEditable()).asPrimary().withAppVersion("2.15.4"));

    /** 暴露方式与 externalURL 由 Harbor 安装表单决定，这里仅声明两个 Secret 引用和各服务的基础配置。 */
    private static Map<String, Object> harborContract() {
        Map<String, Object> contract = new LinkedHashMap<>();
        contract.put("fullnameOverride", "harbor");
        contract.put("existingSecretAdminPassword", "platform-harbor-secrets");
        contract.put("existingSecretSecretKey", "platform-harbor-secrets");
        contract.put("persistence", Map.of("enabled", true, "resourcePolicy", "keep"));
        // Harbor 内置数据库的资源配置位于 internal 下，和外部数据库参数分开。
        contract.put("database", Map.of("type", "internal",
                "internal", Map.of("resources", resources("100m", "256Mi", "1", "1Gi"))));
        // Redis 同样选择内置实例，按其独立的资源请求量和上限配置。
        contract.put("redis", Map.of("type", "internal",
                "internal", Map.of("resources", resources("50m", "128Mi", "500m", "256Mi"))));
        // 其余子组件的资源直接写入各自的 resources，参数依次为 CPU、内存的请求量和上限。
        contract.put("core", Map.of("resources", resources("100m", "256Mi", "1", "1Gi")));
        contract.put("portal", Map.of("resources", resources("50m", "128Mi", "500m", "256Mi")));
        contract.put("registry", Map.of("resources", resources("100m", "256Mi", "1", "1Gi")));
        contract.put("jobservice", Map.of("resources", resources("100m", "256Mi", "1", "1Gi")));
        contract.put("trivy", Map.of("resources", resources("100m", "256Mi", "1", "1Gi")));
        return contract;
    }

    /** Harbor 的 PVC 字段是 chart 原生命名（`*.storageClass` / `*.size`），不是 Prometheus 那套 */
    private static Map<String, Object> harborEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("persistence.persistentVolumeClaim.registry.storageClass", "");
        out.put("persistence.persistentVolumeClaim.registry.size", "20Gi");
        out.put("persistence.persistentVolumeClaim.jobservice.jobLog.storageClass", "");
        out.put("persistence.persistentVolumeClaim.jobservice.jobLog.size", "1Gi");
        out.put("persistence.persistentVolumeClaim.database.storageClass", "");
        out.put("persistence.persistentVolumeClaim.database.size", "5Gi");
        out.put("persistence.persistentVolumeClaim.redis.storageClass", "");
        out.put("persistence.persistentVolumeClaim.redis.size", "1Gi");
        out.put("persistence.persistentVolumeClaim.trivy.storageClass", "");
        out.put("persistence.persistentVolumeClaim.trivy.size", "5Gi");
        out.put("trivy.enabled", false);
        return out;
    }
}

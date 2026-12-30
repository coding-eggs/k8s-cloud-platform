package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.recipe.RecipeDefinition.field;
import static com.coding.platformapi.components.recipe.RecipeDefinition.resources;

/** SeaweedFS 对象存储及 S3 网关的发布配置。 */
public final class SeaweedRecipes {
    private SeaweedRecipes() {
    }

    /** 容量与副本数由专用表单提交，资源限额仍按每个工作负载的配置路径编辑。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, SEAWEEDFS_RELEASES)
                        .supportedActions(ComponentRecipe.STANDARD_ACTIONS)
                        .seaweedStorage(true)
                        .build(),
                field("s3.resources", "S3 网关", "资源限制"),
                field("filer.resources", "Filer", "资源限制"),
                field("volume.resources", "Volume", "资源限制"),
                field("master.resources", "Master", "资源限制"));
    }

    /**
     * 按主发布的固定名称、命名空间和 S3 端口 8333 推导集群内地址。
     * 安装表单和未配置对象存储地址的集群使用此值。平台无法访问 ClusterIP 时需另填外部地址。
     */
    public static String seaweedS3InClusterEndpoint() {
        // 优先使用主发布，未标记主发布时沿用第一项。
        ReleaseSpec seaweed = SEAWEEDFS_RELEASES.stream().filter(ReleaseSpec::primary).findFirst()
                .orElse(SEAWEEDFS_RELEASES.getFirst());
        Object fullname = seaweed.contractValues().get("fullnameOverride");
        String name = fullname instanceof String s && !s.isBlank() ? s : "seaweedfs";
        return "http://" + name + "-s3." + seaweed.namespace() + ":8333";
    }

    /** SeaweedFS 四个工作负载的资源限制默认值（表单的「资源限制」组，可改） */
    private static Map<String, Object> seaweedEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        // S3 并发读取会占用额外缓冲区，原先 512Mi 的限制曾触发 OOMKilled。
        out.put("s3.resources", resources("50m", "128Mi", "500m", "1Gi"));
        // filer：leveldb 缓存常驻 ~450Mi，512Mi 贴着上限
        out.put("filer.resources", resources("50m", "128Mi", "500m", "1Gi"));
        // volume：11 天的 chunk 常驻 ~900Mi
        out.put("volume.resources", resources("100m", "256Mi", "1", "2Gi"));
        // master 的请求量和上限单独配置，不沿用数据卷进程的资源额度。
        out.put("master.resources", resources("50m", "128Mi", "500m", "512Mi"));
        return out;
    }

    /**
     * 集群共用一套 master、volume、filer 和 S3 网关，按桶分配凭据。探测依赖固定的 seaweedfs-master 名称。
     * Chart 用 appVersion 作为镜像标签，升级时需确认对应镜像已发布。此前 4.49.0 安装曾因缺少 4.49 标签失败。
     * S3 不需要 Cloud Drive 的集群级 Pod 读写权限。组件间安全开关与 S3 凭据校验独立。
     * 存储类、容量和副本数由专用表单写入 volume.dataDirs 等嵌套配置。
     */
    private static final List<ReleaseSpec> SEAWEEDFS_RELEASES = List.of(new ReleaseSpec(
            "platform-seaweedfs", "platform-storage", "seaweedfs", "4.48.0",
            Map.of(
                    "fullnameOverride", "seaweedfs",
                    "global", Map.of("seaweedfs", Map.of(
                            "createClusterRole", false,
                            // 组件间加密暂不开；S3 的 AK/SK 校验在 s3.enableAuth
                            "enableSecurity", false)),
                    // 平台在 Helm 执行前准备按桶授权的凭据，网关必须启用校验并引用该 Secret。
                    // 读缓存设为 0 会取消上限，曾在并发查询时耗尽内存，因此固定为 256 MiB。
                    "s3", Map.of("enabled", true, "enableAuth", true,
                            "existingConfigSecret", "platform-seaweedfs-s3-config",
                            "extraArgs", List.of("-readerCacheSizeMB=256"))),
            // ⚠️ 资源限制必须在 editableValues（而不是 contractValues）：mergeValues 里
            //    契约值最后压、用户值压不动它，放错地方的表单改了也不生效
            seaweedEditable()).asPrimary().withAppVersion("4.48"));
}

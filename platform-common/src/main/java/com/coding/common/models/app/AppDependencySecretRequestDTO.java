package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * platform-api → k8s-server：把跨命名空间依赖的凭据 Secret 对齐到应用所在的命名空间。
 *
 * <p>K8s 的 {@code secretKeyRef} 不能跨命名空间，所以实例不在应用命名空间时，平台把它的凭据
 * Secret 复制一份过去（名字由 platform-api 定，带依赖名前缀，避免不同 ns 同名的实例撞车）。
 * 每次发布 / 初始化前对齐一次；目标命名空间里由本应用复制、这次不在清单里的副本会被删掉，
 * 移除依赖或换绑实例后不留孤儿。只认本平台打的标签，用户自建的 Secret 不碰。
 */
@Schema(description = "应用依赖凭据的跨命名空间同步请求")
@Data
public class AppDependencySecretRequestDTO {

    @Schema(description = "应用执行上下文")
    private AppExecutionContext context;
    @Schema(description = "集群标识")
    private String clusterId;

    /** 应用所在的命名空间（副本落在这里） */
    @Schema(description = "应用所在的命名空间（副本落在这里）")
    private String namespace;

    /** 应用 id：副本带这个标签，清理按它收口 */
    @Schema(description = "应用 id：副本带这个标签，清理按它收口")
    private String appId;

    /** 期望存在的副本；空列表 = 只做清理 */
    @Schema(description = "期望存在的副本；空列表 = 只做清理")
    private List<Copy> copies;
    /** 有未查明的依赖时只更新已确认的副本，不能按不完整清单清理。 */
    @Schema(description = "有未查明的依赖时只更新已确认的副本，不能按不完整清单清理")
    private boolean skipPrune;

    /** 列出依赖凭据使用的键名。 */
    public static Set<String> credentialKeys(String code, boolean milvusAuth) {
        return switch (code) {
            case "redis" -> Set.of("password");
            case "mysql" -> Set.of("root");
            case "elasticsearch" -> Set.of("elastic");
            case "postgresql", "rabbitmq" -> Set.of("username", "password");
            case "milvus" -> milvusAuth ? Set.of("username", "password") : Set.of("accesskey", "secretkey");
            default -> Set.of();
        };
    }

    /**
     * 确定依赖凭据名称。
     *
     * @param code 用于选择凭据命名规则的中间件产品编码
     * @param name 用于生成凭据 Secret 名称的中间件实例名
     * @param milvusAuth 仅对 Milvus 生效，为真时选择认证凭据，否则选择存储凭据
     * @return 按产品规则生成的 Secret 名称，未定义命名规则时返回 {@code null}
     */
    public static String credentialName(String code, String name, boolean milvusAuth) {
        return switch (code) {
            case "redis" -> name + "-credentials";
            case "mysql" -> name + "-secrets";
            case "elasticsearch" -> name + "-es-elastic-user";
            case "postgresql" -> name + "-app";
            case "rabbitmq" -> name + "-default-user";
            case "milvus" -> name + (milvusAuth ? "-milvus-auth" : "-milvus-storage");
            default -> null;
        };
    }

    /**
     * 生成跨命名空间依赖凭据在应用命名空间中的副本 Secret 名称。
     *
     * @param appId 应用标识
     * @param depKey 应用内的依赖键，用于区分不同依赖的副本
     * @param sourceName 来源 Secret 名称，拼接后超长时改用该名称的短摘要
     */
    public static String mirrorSecretName(String appId, String depKey, String sourceName) {
        String app = appId == null || appId.isBlank()
                ? "app" : appId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.-]", "-");
        String name = "mwdep-" + app + "-" + depKey + "-" + sourceName;
        if (name.length() <= 253) {
            return name;
        }
        return "mwdep-" + app + "-" + depKey + "-" + shortHash(sourceName);
    }

    private static String shortHash(String name) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(sha.digest(name.getBytes(StandardCharsets.UTF_8)), 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 一份副本：把 {@code sourceNamespace/sourceName} 复制成应用命名空间里的 {@code targetName}。 */
    @Schema(description = "一组源 Secret 与目标 Secret 的复制关系")
    @Data
    public static class Copy {

        @Schema(description = "依赖键")
        private String dependencyKey;
        @Schema(description = "来源命名空间")
        private String sourceNamespace;

        @Schema(description = "源 Secret 名称")
        private String sourceName;

        @Schema(description = "目标 Secret 名称")
        private String targetName;

        /**
         * 本次发布（或初始化）真的会用到这个依赖。false = 只是登记着的依赖，副本照建，
         * 但来源 Secret 暂时读不到时不挡发布（例如实例还在创建、凭据 Secret 尚未生成）。
         */
        @Schema(description = "本次发布（或初始化）真的会用到这个依赖")
        private boolean required;

        /** 构造包含来源命名空间的凭据复制描述。 */
        public static Copy of(String sourceNamespace, String sourceName, String targetName, boolean required) {
            Copy c = new Copy();
            c.setSourceNamespace(sourceNamespace);
            c.setSourceName(sourceName);
            c.setTargetName(targetName);
            c.setRequired(required);
            return c;
        }
    }
}

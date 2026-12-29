package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 实例的连接方式（创建成功后弹给用户）。
 *
 * <p>只给**集群内**地址：平台不替用户做集群外暴露（Ingress/NodePort 属于租户自己的网络决定）。
 * 凭据给的是「去哪个 Secret 的哪个键取」，不把口令回传给前端。
 */
@Schema(description = "中间件实例的连接方式与访问地址")
@Data
public class MiddlewareConnectionDTO {

    /**
     * 连接信息中的展示项。
     *
     * @param label 连接信息显示名称
     * @param value 对应的展示值
     */
    @Schema(description = "中间件连接详情中的单个展示项")
    public record Line(
            @Schema(description = "连接信息显示名称") String label,
            @Schema(description = "对应的展示值") String value) {
    }

    @Schema(description = "中间件实例名称")
    private String instanceName;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 集群内访问地址（Service DNS + 端口） */
    @Schema(description = "集群内访问地址（Service DNS + 端口）")
    private List<Line> endpoints;

    /** 凭据位置（用户名 / 密码在哪个 Secret 的哪个键） */
    @Schema(description = "凭据位置（用户名 / 密码在哪个 Secret 的哪个键）")
    private List<Line> credentials;

    /** 附加说明（无认证、需要集群内访问等） */
    @Schema(description = "附加说明（无认证、需要集群内访问等）")
    private String note;

    /** 机器可用的结构化连接信息（应用编排的依赖注入只认它，不要在别处再拼一遍约定）。 */
    @Schema(description = "机器可用的结构化连接信息（应用编排的依赖注入只认它，不要在别处再拼一遍约定）")
    private ConnInfo info;

    /** 注入用的连接信息：地址 + 凭据**位置**（永远是 Secret 名 + 键，不含口令）。 */
    @Schema(description = "用于应用注入的中间件地址与凭据引用")
    @Data
    public static class ConnInfo {

        /** mysql / postgresql / redis / kafka / rabbitmq / elasticsearch / nacos / milvus */
        @Schema(description = "协议（mysql / postgresql / redis / kafka / rabbitmq / elasticsearch / nacos / milvus）")
        private String protocol;

        /** 集群内地址（Service DNS 名或完整 URL） */
        @Schema(description = "集群内地址（Service DNS 名或完整 URL）")
        private String host;

        @Schema(description = "连接端口")
        private Integer port;

        @Schema(description = "Secret 名称")
        private String secretName;

        /**
         * 凭据 Secret 实际所在的命名空间；与工作负载同命名空间时为 null。
         *
         * <p>跨命名空间绑定的依赖，{@code secretName} 已被改写为复制到应用命名空间后的名字，
         * 这里记来源（k8s-server 复制/对账时用）。
         */
        @Schema(description = "凭据 Secret 实际所在的命名空间；与工作负载同命名空间时为 null")
        private String secretNamespace;

        @Schema(description = "存放用户名的数据键")
        private String usernameKey;

        @Schema(description = "存放密码的数据键")
        private String passwordKey;

        /** 需要额外约定的键（例如 ES 的 index 前缀）；v1 只读不写。 */
        @Schema(description = "需要额外约定的键（例如 ES 的 index 前缀）；v1 只读不写")
        private Map<String, String> extra = Map.of();

        /**
         * 从集群内访问地址开始组装连接信息，需要认证时再指定凭据所在的 Secret 和数据键。
         *
         * @param protocol 中间件连接协议
         * @param host 集群内的服务域名或完整 URL
         * @param port 服务连接端口
         * @return 仅初始化协议、地址和端口的连接信息构造器
         */
        public static Builder of(String protocol, String host, Integer port) {
            return new Builder(protocol, host, port);
        }

        /** 分步组装中间件连接信息。 */
        public static class Builder {

            private final ConnInfo info = new ConnInfo();

            Builder(String protocol, String host, Integer port) {
                info.protocol = protocol;
                info.host = host;
                info.port = port;
            }

            /** 凭据在哪个 Secret 的哪个键；无认证的中间件不要调它。 */
            public Builder secret(String secretName, String usernameKey, String passwordKey) {
                info.secretName = secretName;
                info.usernameKey = usernameKey;
                info.passwordKey = passwordKey;
                return this;
            }

            /**
             * 替换协议特有的连接参数，传入 {@code null} 时清空。非空映射由连接信息直接引用。
             *
             * @param extra 中间件的附加参数，如索引前缀
             * @return 当前构造器，供继续配置连接信息
             */
            public Builder extra(Map<String, String> extra) {
                info.extra = extra == null ? Map.of() : extra;
                return this;
            }

            public ConnInfo build() {
                return info;
            }
        }
    }
}

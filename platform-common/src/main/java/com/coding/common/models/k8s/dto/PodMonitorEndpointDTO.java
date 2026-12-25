package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * PodMonitor 抓取端点（monitoring.coreos.com/v1，spec.podMetricsEndpoints[] 项）。
 * 覆盖常用抓取参数 + 鉴权/TLS 常用项 + honorLabels + relabeling 结构化列表。
 * bearerTokenFile 未建模（本 OAS 未见），update 时靠 fetch-overlay 原样保留。
 */
@Schema(description = "Pod 指标抓取端点配置")
@Data
public class PodMonitorEndpointDTO {

    /** 端口名或端口号（DTO 层单一字段；CRD 边界按 §converter 规则拆 port / portNumber） */
    @Schema(description = "端口名或端口号（DTO 层单一字段；CRD 边界按 §converter 规则拆 port / portNumber）")
    private String port;

    /** 抓取路径，缺省 /metrics */
    @Schema(description = "抓取路径，缺省 /metrics")
    private String path;

    /** 抓取间隔，如 30s */
    @Schema(description = "抓取间隔，如 30s")
    private String interval;

    /** 抓取超时，如 10s（须小于 interval） */
    @Schema(description = "抓取超时，如 10s（须小于 interval）")
    private String scrapeTimeout;

    /** 抓取协议：http / https */
    @Schema(description = "抓取协议：http / https")
    private String scheme;

    /** 抓取 URL 附加参数（map[string][]string） */
    @Schema(description = "抓取 URL 附加参数（map[string][]string）")
    private Map<String, List<String>> params;

    /** Basic 鉴权（username/password 各引用一个 Secret） */
    @Schema(description = "Basic 鉴权（username/password 各引用一个 Secret）")
    private BasicAuth basicAuth;

    /** Bearer Token（引用 Secret 的 name/key） */
    @Schema(description = "Bearer Token（引用 Secret 的 name/key）")
    private SecretRef bearerTokenSecret;

    /** TLS 常用项 */
    @Schema(description = "TLS 常用项")
    private TlsConfig tlsConfig;

    /** 目标标签与指标自带标签同名冲突时：true=以指标自带标签为准 */
    @Schema(description = "目标标签与指标自带标签同名冲突时：true=以指标自带标签为准")
    private Boolean honorLabels;

    /** 抓取前重打标规则 */
    @Schema(description = "抓取前重打标规则")
    private List<Relabeling> relabelings;

    /** 抓取后指标重打标规则 */
    @Schema(description = "抓取后指标重打标规则")
    private List<Relabeling> metricRelabelings;

    /** Secret 引用（name + key）：basicAuth.username / password、bearerTokenSecret 共用 */
    @Data
    @Schema(name = "PodMonitorEndpointSecretRef", description = "Pod 指标抓取使用的 Secret 数据键引用")
    public static class SecretRef {
        @Schema(description = "Secret 名称")
        private String name;
        @Schema(description = "Secret 中的数据键")
        private String key;
    }

    /** Basic 鉴权 */
    @Data
    @Schema(name = "PodMonitorEndpointBasicAuth", description = "Pod 指标抓取的基本认证配置")
    public static class BasicAuth {
        @Schema(description = "用户名")
        private SecretRef username;
        @Schema(description = "密码")
        private SecretRef password;
    }

    /** TLS 常用项（insecureSkipVerify / serverName；ca/cert/keySecret 靠 overlay 保留） */
    @Data
    @Schema(name = "PodMonitorEndpointTlsConfig", description = "Pod 指标抓取的 TLS 配置")
    public static class TlsConfig {
        @Schema(description = "是否跳过服务端证书校验")
        private Boolean insecureSkipVerify;
        @Schema(description = "TLS 服务端名称")
        private String serverName;
    }

    /** Relabeling / MetricRelabeling 单条规则 */
    @Data
    @Schema(name = "PodMonitorEndpointRelabeling", description = "Pod 指标抓取的标签重写规则")
    public static class Relabeling {
        /** 源标签列表（如 __meta_kubernetes_pod_name） */
        @Schema(description = "源标签列表（如 __meta_kubernetes_pod_name）")
        private List<String> sourceLabels;
        @Schema(description = "目标标签")
        private String targetLabel;
        @Schema(description = "正则表达式")
        private String regex;
        @Schema(description = "替换内容")
        private String replacement;
        @Schema(description = "源标签值分隔符")
        private String separator;
        @Schema(description = "哈希取模的模数")
        private Long modulus;
        /** replace / keep / drop / hashmod / labelmap / labeldrop / labelkeep */
        @Schema(description = "操作类型（replace / keep / drop / hashmod / labelmap / labeldrop / labelkeep）")
        private String action;
    }

}

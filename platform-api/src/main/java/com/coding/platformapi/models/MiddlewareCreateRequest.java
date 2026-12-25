package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/instance/create} 的请求体。 */
@Schema(description = "中间件实例创建请求")
@Data
public class MiddlewareCreateRequest {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "中间件产品编码")
    private String code;
    @Schema(description = "部署模式")
    private String mode;
    @Schema(description = "命名空间名称")
    private String namespace;

    /** 由应用画布创建时：来源应用与节点 key；商店直接创建时为空 */
    @Schema(description = "由应用画布创建时：来源应用与节点 key；商店直接创建时为空")
    private String appId;

    @Schema(description = "应用节点标识")
    private String appNodeId;
    @Schema(description = "显示名称")
    private String displayName;
    @Schema(description = "中间件版本")
    private String version;
    @Schema(description = "副本数")
    private Integer replicas;

    /** Redis 集群形态：每个主分片的从节点数（默认 1；0 = 无从节点） */
    @Schema(description = "Redis 集群形态：每个主分片的从节点数（默认 1；0 = 无从节点）")
    private Integer replicasPerShard;
    @Schema(description = "CPU 请求量")
    private String cpuRequest;
    @Schema(description = "CPU 上限")
    private String cpuLimit;
    @Schema(description = "内存请求量")
    private String memoryRequest;
    @Schema(description = "内存上限")
    private String memoryLimit;
    @Schema(description = "存储容量")
    private String storageSize;
    @Schema(description = "存储类名称")
    private String storageClass;
    /** Elasticsearch：是否同时部署 Kibana（ECH 的 Kibana CR，指向本实例） */
    @Schema(description = "Elasticsearch：是否同时部署 Kibana（ECH 的 Kibana CR，指向本实例）")
    private Boolean kibana;

    /** 是否启用 TLS（ECT 自签证书）；缺省 true。仅 Elasticsearch/Kibana 支持关闭 */
    @Schema(description = "是否启用 TLS（ECT 自签证书）；缺省 true")
    private Boolean tls;

    /** Elasticsearch：是否安装 IK 中文分词器（initContainer 下载 analysis-ik） */
    @Schema(description = "Elasticsearch：是否安装 IK 中文分词器（initContainer 下载 analysis-ik）")
    private Boolean ik;

    /** 是否采集业务指标（默认关）：装 exporter / 打开指标端点 + 建 Service & ServiceMonitor */
    @Schema(description = "是否采集业务指标（默认关）：装 exporter / 打开指标端点 + 建 Service & ServiceMonitor")
    private Boolean metricsEnabled;

    /** Milvus：etcd 节点数（1~3；null = 单节点 1、集群 3） */
    @Schema(description = "Milvus：etcd 节点数（1~3；null = 单节点 1、集群 3）")
    private Integer etcdReplicas;

    /** Milvus：对象存储来源，PLATFORM / CUSTOM */
    @Schema(description = "Milvus：对象存储来源，PLATFORM / CUSTOM")
    private String objectStorageType;

    /** Milvus：S3 endpoint（CUSTOM 由用户填；PLATFORM 由平台填） */
    @Schema(description = "Milvus：S3 endpoint（CUSTOM 由用户填；PLATFORM 由平台填）")
    private String objectStorageEndpoint;

    /** Milvus：桶名（PLATFORM 由平台填；CUSTOM 由用户填） */
    @Schema(description = "Milvus：桶名（PLATFORM 由平台填；CUSTOM 由用户填）")
    private String objectStorageBucket;

    /** Milvus：S3 AccessKey（只用于写 Secret，不落库） */
    @Schema(description = "Milvus：S3 AccessKey（只用于写 Secret，不落库）")
    private String objectStorageAccessKey;

    /** Milvus：S3 SecretKey（只用于写 Secret，不落库） */
    @Schema(description = "Milvus：S3 SecretKey（只用于写 Secret，不落库）")
    private String objectStorageSecretKey;

    /** Milvus：S3 是否走 TLS（null/false = 明文） */
    @Schema(description = "Milvus：S3 是否走 TLS（null/false = 明文）")
    private Boolean objectStorageUseSsl;

    /** Milvus：单节点本地数据盘（默认 10Gi；集群形态不使用） */
    @Schema(description = "Milvus：单节点本地数据盘（默认 10Gi；集群形态不使用）")
    private String localStorageSize;

    /**
     * Milvus：是否开启鉴权（默认关）。root 口令由平台生成（不落库，
     * 只在 Kubernetes 的 Secret {@code <名称>-milvus-auth} 里），用户名固定 {@code root}。
     */
    @Schema(description = "Milvus：是否开启鉴权（默认关）")
    private Boolean authEnabled;
    /** 仅管理员代管轨使用；租户轨以 token 为准 */
    @Schema(description = "租户标识，管理员代管时使用，租户请求以令牌为准")
    private String tenantId;

    /** 镜像来源：PLATFORM（默认，平台 Harbor）/ OFFICIAL（上游官方） */
    @Schema(description = "镜像来源：PLATFORM（默认，平台 Harbor）/ OFFICIAL（上游官方）")
    private String imageSource;
}

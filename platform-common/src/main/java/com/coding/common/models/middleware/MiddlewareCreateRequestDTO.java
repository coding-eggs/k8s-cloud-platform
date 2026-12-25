package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** platform-api → k8s-server：创建一个中间件实例。密码由 api 生成，随请求下发。 */
@Schema(description = "在目标集群创建中间件实例的请求")
@Data
public class MiddlewareCreateRequestDTO {

    @Schema(description = "实例标识")
    private String instanceId;

    @Schema(description = "集群标识")
    private String clusterId;

    /** 中间件 code */
    @Schema(description = "中间件 code")
    private String code;

    /** SINGLE / CLUSTER / SENTINEL / STANDALONE / HA */
    @Schema(description = "模式（SINGLE / CLUSTER / SENTINEL / STANDALONE / HA）")
    private String mode;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 平台生成的 K8s 对象名 */
    @Schema(description = "平台生成的 K8s 对象名")
    private String name;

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

    /** Elasticsearch：是否同时创建 Kibana CR（其余中间件忽略） */
    @Schema(description = "Elasticsearch：是否同时创建 Kibana CR（其余中间件忽略）")
    private Boolean kibana;

    /** 是否启用 TLS（自签证书）；null/true = 开启。目前只有 Elasticsearch/Kibana 支持关闭 */
    @Schema(description = "是否启用 TLS（自签证书）；null/true = 开启")
    private Boolean tls;

    /** Elasticsearch：是否安装 IK 中文分词器 */
    @Schema(description = "Elasticsearch：是否安装 IK 中文分词器")
    private Boolean ik;

    /**
     * 是否采集**业务指标**（默认关）：决定要不要装 exporter（Redis/ES/MySQL）、打开指标端点（Kafka/Nacos）
     * 以及建 Service + ServiceMonitor。资源用量（CPU/内存/网络/磁盘）不受这个开关影响。
     */
    @Schema(description = "是否采集业务指标（默认关）：决定要不要装 exporter（Redis/ES/MySQL）、打开指标端点（Kafka/Nacos） 以及建 Service + ServiceMonitor")
    private Boolean metricsEnabled;

    /** Milvus：etcd 节点数（1~3；null = 单节点 1、集群 3） */
    @Schema(description = "Milvus：etcd 节点数（1~3；null = 单节点 1、集群 3）")
    private Integer etcdReplicas;

    /** Milvus：对象存储来源，PLATFORM / CUSTOM */
    @Schema(description = "Milvus：对象存储来源，PLATFORM / CUSTOM")
    private String objectStorageType;

    /** Milvus：S3 endpoint（CUSTOM 由用户填；PLATFORM 由平台填集群内地址） */
    @Schema(description = "Milvus：S3 endpoint（CUSTOM 由用户填；PLATFORM 由平台填集群内地址）")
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
     * Milvus：是否开启鉴权（默认关）。开启后 root 口令取 {@link #password}，
     * 由 k8s-server 写进 Secret {@code <名称>-milvus-auth}（键 username / password），
     * CR 只引用 Secret（密码不落 CR）。
     */
    @Schema(description = "Milvus：是否开启鉴权（默认关）")
    private Boolean authEnabled;

    /** 平台生成的初始密码；只用于创建 Secret，不落库、不记日志 */
    @Schema(description = "平台生成的初始密码；只用于创建 Secret，不落库、不记日志")
    private String password;

    /** 管理员代管轨显式指定的租户；租户轨以 token 为准（k8s-server 会忽略不一致的值） */
    @Schema(description = "管理员代管轨显式指定的租户；租户轨以 token 为准（k8s-server 会忽略不一致的值）")
    private String tenantId;

    /**
     * 镜像仓库（host[:端口]，不带 scheme）与项目：非空时把 CR 里的镜像改写到平台 Harbor。
     *
     * <p>由 platform-api 按租户/集群配置填入；空 = 用上游官方镜像（行为与纳管之前一致）。
     */
    @Schema(description = "镜像仓库（host[:端口]，不带 scheme）与项目：非空时把 CR 里的镜像改写到平台 Harbor")
    private String imageRegistryHost;
    @Schema(description = "镜像仓库项目")
    private String imageRegistryProject;
}

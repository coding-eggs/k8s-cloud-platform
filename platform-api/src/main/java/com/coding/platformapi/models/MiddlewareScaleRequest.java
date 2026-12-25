package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** {@code POST /middleware/instance/scale} 的请求体。 */
@Schema(description = "中间件实例扩缩容请求")
@Data
public class MiddlewareScaleRequest {
    @Schema(description = "实例标识")
    private String instanceId;
    @Schema(description = "副本数")
    private Integer replicas;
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

    /** Elasticsearch：是否安装 IK 分词器（true = 幂等安装；false/null = 不处理，单向不回退） */
    @Schema(description = "Elasticsearch：是否安装 IK 分词器（true = 幂等安装；false/null = 不处理，单向不回退）")
    private Boolean ik;

    /**
     * Elasticsearch：Kibana 附属实例（**唯一可双向的编辑项**）。
     * null = 不处理；true = 确保存在（缺则按线上 ES 的版本/TLS 补建）；false = 确保不存在（删除 Kibana CR）。
     */
    @Schema(description = "Elasticsearch：Kibana 附属实例（唯一可双向的编辑项）")
    private Boolean kibana;

    /** 业务指标：true = 幂等开启（装 exporter + 建采集资源）；单向，不支持关闭 */
    @Schema(description = "业务指标：true = 幂等开启（装 exporter + 建采集资源）；单向，不支持关闭")
    private Boolean metricsEnabled;

    @Schema(description = "租户标识")
    private String tenantId;
}

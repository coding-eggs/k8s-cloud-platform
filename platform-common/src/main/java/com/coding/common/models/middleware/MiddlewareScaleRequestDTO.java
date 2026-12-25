package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** platform-api → k8s-server：实例扩容。 */
@Schema(description = "中间件实例扩缩容请求")
@Data
public class MiddlewareScaleRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "中间件产品编码")
    private String code;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "实例名称")
    private String name;

    /** 实例形态（SINGLE/CLUSTER/...）：扩容规则依赖它，不能只看请求参数 */
    @Schema(description = "实例形态（SINGLE/CLUSTER/...）：扩容规则依赖它，不能只看请求参数")
    private String mode;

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

    /** Elasticsearch：是否安装 IK 分词器（幂等；null/false = 不处理） */
    @Schema(description = "Elasticsearch：是否安装 IK 分词器（幂等；null/false = 不处理）")
    private Boolean ik;

    /**
     * Elasticsearch：Kibana 附属实例的**三态**期望（唯一可双向的编辑项）。
     * <ul>
     *   <li>{@code null} = 不处理（缺省；老前端/其它中间件都走这条）</li>
     *   <li>{@code true} = 确保存在 —— 不存在时按线上 ES CR 的版本/TLS 补建</li>
     *   <li>{@code false} = 确保不存在 —— 存在则删除 Kibana CR（ES 与数据不受影响）</li>
     * </ul>
     */
    @Schema(description = "Elasticsearch：Kibana 附属实例的三态期望（唯一可双向的编辑项）")
    private Boolean kibana;

    /** 实例台账 id（采集资源的平台标签要用） */
    @Schema(description = "实例台账 id（采集资源的平台标签要用）")
    private String instanceId;

    /**
     * 业务指标：true = 幂等开启（装 exporter / 建 Service + ServiceMonitor）。
     * null/false = 不处理 —— **单向，不回退**（关掉 exporter 需要改 CR 并重启，不在编辑范围）。
     */
    @Schema(description = "业务指标：true = 幂等开启（装 exporter / 建 Service + ServiceMonitor）")
    private Boolean metricsEnabled;

    /** Nacos（chart）重新 upgrade 时要用；其它中间件忽略 */
    @Schema(description = "Nacos（chart）重新 upgrade 时要用；其它中间件忽略")
    private String storageClass;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;

    /** 镜像仓库（同创建请求）：扩缩容重写 Pod 模板时不能把镜像丢回上游 */
    @Schema(description = "镜像仓库（同创建请求）：扩缩容重写 Pod 模板时不能把镜像丢回上游")
    private String imageRegistryHost;
    @Schema(description = "镜像仓库项目")
    private String imageRegistryProject;
}

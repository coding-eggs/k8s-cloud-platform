package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** k8s-server → platform-api：单个实例的实时状态（由 CR/工作负载推导）。 */
@Schema(description = "中间件实例的部署与就绪状态")
@Data
public class MiddlewareStatusResultDTO {

    @Schema(description = "实例名称")
    private String name;

    /** READY / DEGRADED / FAILED / CREATING */
    @Schema(description = "状态（READY / DEGRADED / FAILED / CREATING）")
    private String status;

    @Schema(description = "状态说明")
    private String message;

    @Schema(description = "就绪副本数")
    private Integer readyReplicas;

    @Schema(description = "副本数")
    private Integer replicas;

    /**
     * 实际部署的版本（列表 / 详情的「版本」列）。
     *
     * <p>只有 ES/Kafka/Milvus 有版本下拉，台账里记的就是它；其余中间件的版本由 Operator/chart
     * 决定，台账里是空的，只能从线上推（CR 里的显式版本，或首个 Pod 的镜像 tag）。
     * null = 推不出来（还没有 Pod / 镜像没有 tag），调用方保留台账值。
     */
    @Schema(description = "实际部署的版本（列表 / 详情的「版本」列）")
    private String version;
}

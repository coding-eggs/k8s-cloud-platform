package com.coding.common.models.pipeline;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 一块「待重试工作区」（命名空间里保留中的平台工作区 PVC）。
 *
 * @param name         PVC 名（`platform-pipeline-ws-<runName>`）；清理时按它删
 * @param runName      这块卷属于哪条运行（来自标签）
 * @param createdAt    PVC 创建时间
 * @param retainUntil  保留到什么时候（注解原文，RFC3339 UTC）
 * @param sizeBytes    请求容量（基础单位：字节）
 * @param deleting     Kubernetes 已受理删除，不能再续跑或重复清理
 */
@Schema(description = "待重试流水线工作区的存储与保留信息")
public record PipelineRetryWorkspaceDTO(
        @Schema(description = "PVC 名（platform-pipeline-ws-<runName>）；清理时按它删") String name,
        @Schema(description = "这块卷属于哪条运行（来自标签）") String runName,
        @Schema(description = "PVC 创建时间") String createdAt,
        @Schema(description = "工作区保留截止时间（RFC3339，UTC）") String retainUntil,
        @Schema(description = "请求容量（基础单位：字节）") long sizeBytes,
        @Schema(description = "Kubernetes 已受理删除，不能再续跑或重复清理") boolean deleting) {
}

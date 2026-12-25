package com.coding.common.models.pipeline;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 待重试工作区的列表结果。
 *
 * @param count      可清理的工作区数量，不含使用中或正在删除的卷
 * @param totalBytes 总请求容量（基础单位：字节）—— 前端格式化成 GiB 显示
 * @param items 工作区明细列表
 * @param deletingCount 正在等待 Kubernetes 完成删除的工作区数量
 */
@Schema(description = "待重试工作区清单、清理状态与容量汇总")
public record PipelineRetryWorkspacesDTO(
        @Schema(description = "可清理的工作区数量，不含使用中或正在删除的卷") int count,
        @Schema(description = "总请求容量（基础单位：字节）") long totalBytes,
        @Schema(description = "工作区明细列表") List<PipelineRetryWorkspaceDTO> items,
        @Schema(description = "正在等待 Kubernetes 完成删除的工作区数量") int deletingCount) {
}

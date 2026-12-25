package com.coding.common.models.pipeline;

import java.util.List;

/**
 * 待重试工作区的列表结果。
 *
 * @param count      可清理的工作区数量，不含使用中或正在删除的卷
 * @param totalBytes 总请求容量（基础单位：字节）—— 前端格式化成 GiB 显示
 * @param items 工作区明细列表
 * @param deletingCount 正在等待 Kubernetes 完成删除的工作区数量
 */
public record PipelineRetryWorkspacesDTO(int count, long totalBytes,
                                         List<PipelineRetryWorkspaceDTO> items, int deletingCount) {
}

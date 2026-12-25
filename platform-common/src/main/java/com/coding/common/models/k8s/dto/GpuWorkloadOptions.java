package com.coding.common.models.k8s.dto;

import java.util.List;

/**
 * Effective namespace approvals and only the placement information needed to consume them.
 *
 * @param state 选项状态
 * @param rows 工作负载可选规格
 * @param warnings 警告信息
 */
public record GpuWorkloadOptions(String state, List<Row> rows, List<String> warnings) {
    /**
     * 工作负载可选的 GPU 资源项。
     *
     * @param specId GPU 规格标识
     * @param product GPU 型号
     * @param nominalGb 标称显存容量（GB）
     * @param resourceKey 配额资源键
     * @param mode 配额模式
     * @param hard 配额上限
     * @param used 已用配额
     * @param remaining 剩余配额
     * @param validationStatuses 验收状态集合
     * @param officialStatuses 官方状态集合
     */
    public record Row(String specId, String product, Long nominalGb, String resourceKey, String mode,
                      Long hard, Long used, Long remaining,
                      List<String> validationStatuses, List<String> officialStatuses) {}
}

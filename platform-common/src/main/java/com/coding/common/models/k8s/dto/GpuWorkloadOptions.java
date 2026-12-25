package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * Effective namespace approvals and only the placement information needed to consume them.
 *
 * @param state 选项状态
 * @param rows 工作负载可选规格
 * @param warnings 警告信息
 */
@Schema(description = "工作负载可用的 GPU 规格与配额状态")
public record GpuWorkloadOptions(
        @Schema(description = "选项状态") String state,
        @Schema(description = "工作负载可选规格") List<Row> rows,
        @Schema(description = "警告信息") List<String> warnings) {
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
    @Schema(name = "GpuWorkloadOption", description = "工作负载可选的单个 GPU 规格、配额与验收状态")
    public record Row(
            @Schema(description = "GPU 规格标识") String specId,
            @Schema(description = "GPU 型号") String product,
            @Schema(description = "标称显存容量（GB）") Long nominalGb,
            @Schema(description = "配额资源键") String resourceKey,
            @Schema(description = "配额模式") String mode,
            @Schema(description = "配额上限") Long hard,
            @Schema(description = "已用配额") Long used,
            @Schema(description = "剩余配额") Long remaining,
            @Schema(description = "验收状态集合") List<String> validationStatuses,
            @Schema(description = "官方状态集合") List<String> officialStatuses) {}
}

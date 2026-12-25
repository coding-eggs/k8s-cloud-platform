package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * Tenant-facing inventory with no node names, selectors, or other namespaces' limits.
 *
 * @param namespaceUid 命名空间 UID
 * @param revision 配额修订版本
 * @param state 选项状态
 * @param rows 各规格申请选项
 */
@Schema(description = "租户可申请的 GPU 配额选项与当前状态")
public record GpuRequestOptions(
        @Schema(description = "命名空间 UID") String namespaceUid,
        @Schema(description = "配额修订版本") long revision,
        @Schema(description = "选项状态") String state,
        @Schema(description = "各规格申请选项") List<Option> rows) {
    /**
     * 申请时可选择的 GPU 资源项。
     *
     * @param specId GPU 规格标识
     * @param product GPU 型号
     * @param nominalGb 标称显存容量（GB）
     * @param resourceKey 配额资源键
     * @param mode 配额模式
     * @param hard 配额上限
     * @param used 已用配额
     * @param remaining 剩余配额
     * @param allocatable 可分配量
     */
    @Schema(name = "GpuRequestOption", description = "可申请的单个 GPU 规格与配额信息")
    public record Option(
            @Schema(description = "GPU 规格标识") String specId,
            @Schema(description = "GPU 型号") String product,
            @Schema(description = "标称显存容量（GB）") Long nominalGb,
            @Schema(description = "配额资源键") String resourceKey,
            @Schema(description = "配额模式") String mode,
            @Schema(description = "配额上限") Long hard,
            @Schema(description = "已用配额") Long used,
            @Schema(description = "剩余配额") Long remaining,
            @Schema(description = "可分配量") Long allocatable) {}
}

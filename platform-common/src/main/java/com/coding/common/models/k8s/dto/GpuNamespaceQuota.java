package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 表示命名空间 GPU 配额及其使用的资源键。 */
public final class GpuNamespaceQuota {
    public static final String RESOURCE_PREFIX = "deviceclass.resource.kubernetes.io/";
    private GpuNamespaceQuota() {}
    /**
     * 命名空间 GPU 配额的查询范围。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     */
    @Schema(name = "GpuNamespaceQuotaQuery", description = "按集群和命名空间查询 GPU 配额的条件")
    public record Query(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace) {}
    /**
     * 待提交的 GPU 配额变更。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param namespaceUid 命名空间 UID
     * @param revision 配额修订版本
     * @param limits 各项配额上限
     * @param revoke 待撤销的配额项
     */
    @Schema(name = "GpuNamespaceQuotaChange", description = "命名空间 GPU 配额调整与撤销请求")
    public record Change(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "命名空间 UID") String namespaceUid,
            @Schema(description = "配额修订版本") Long revision,
            @Schema(description = "各项配额上限") Map<String,BigDecimal> limits,
            @Schema(description = "待撤销的配额项") List<String> revoke) {}
    /**
     * 单项 GPU 资源对应的配额信息。
     *
     * @param specId GPU 规格标识
     * @param resourceKey 配额资源键
     * @param mode 配额模式
     * @param hard 配额上限
     * @param used 已用配额
     * @param remaining 剩余配额
     * @param allocatable 可分配量
     * @param product GPU 型号
     * @param nominalGb 标称显存容量（GB）
     */
    @Schema(name = "GpuNamespaceQuotaRow", description = "单个 GPU 规格的配额上限、用量与余量")
    public record Row(
            @Schema(description = "GPU 规格标识") String specId,
            @Schema(description = "配额资源键") String resourceKey,
            @Schema(description = "配额模式") String mode,
            @Schema(description = "配额上限") Long hard,
            @Schema(description = "已用配额") Long used,
            @Schema(description = "剩余配额") Long remaining,
            @Schema(description = "可分配量") Long allocatable,
            @Schema(description = "GPU 型号") String product,
            @Schema(description = "标称显存容量（GB）") Long nominalGb) {
        /**
         * 分别保留命名空间配额余量和集群可分配量，省略 GPU 型号和标称显存。
         *
         * @param specId GPU 规格标识
         * @param resourceKey 该规格对应的配额资源键
         * @param mode 该规格的配额模式或状态
         * @param hard 命名空间配额上限
         * @param used 命名空间已用配额
         * @param remaining 命名空间剩余配额
         * @param allocatable 集群内该规格的可分配量
         */
        public Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining, Long allocatable) {
            this(specId, resourceKey, mode, hard, used, remaining, allocatable, null, null);
        }
        /**
         * 仅记录命名空间配额，集群可分配量、GPU 型号和标称显存均留空。
         *
         * @param specId GPU 规格标识
         * @param resourceKey 该规格对应的配额资源键
         * @param mode 该规格的配额模式或状态
         * @param hard 命名空间配额上限
         * @param used 命名空间已用配额
         * @param remaining 命名空间剩余配额
         */
        public Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining) {
            this(specId, resourceKey, mode, hard, used, remaining, null);
        }
    }
    /**
     * 命名空间 GPU 配额的整体视图。
     *
     * @param namespaceUid 命名空间 UID
     * @param revision 配额修订版本
     * @param state 配额状态
     * @param message 状态说明
     * @param rows 各规格配额明细
     */
    @Schema(name = "GpuNamespaceQuotaView", description = "命名空间 GPU 配额的版本、状态与规格明细")
    public record View(
            @Schema(description = "命名空间 UID") String namespaceUid,
            @Schema(description = "配额修订版本") long revision,
            @Schema(description = "配额状态") String state,
            @Schema(description = "状态说明") String message,
            @Schema(description = "各规格配额明细") List<Row> rows) {}
}

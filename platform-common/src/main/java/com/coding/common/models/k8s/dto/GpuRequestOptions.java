package com.coding.common.models.k8s.dto;

import java.util.List;

/**
 * Tenant-facing inventory with no node names, selectors, or other namespaces' limits.
 *
 * @param namespaceUid 命名空间 UID
 * @param revision 配额修订版本
 * @param state 选项状态
 * @param rows 各规格申请选项
 */
public record GpuRequestOptions(String namespaceUid, long revision, String state, List<Option> rows) {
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
    public record Option(String specId, String product, Long nominalGb, String resourceKey, String mode,
                         Long hard, Long used, Long remaining, Long allocatable) {}
}

package com.coding.common.models.k8s.dto;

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
    public record Query(String clusterId, String namespace) {}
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
    public record Change(String clusterId, String namespace, String namespaceUid, Long revision,
                         Map<String,BigDecimal> limits, List<String> revoke) {}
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
    public record Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining,
                      Long allocatable, String product, Long nominalGb) {
        public Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining, Long allocatable) {
            this(specId, resourceKey, mode, hard, used, remaining, allocatable, null, null);
        }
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
    public record View(String namespaceUid, long revision, String state, String message, List<Row> rows) {}
}

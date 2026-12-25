package com.coding.common.models.k8s.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 表示命名空间 GPU 配额及其使用的资源键。 */
public final class GpuNamespaceQuota {
    public static final String RESOURCE_PREFIX = "deviceclass.resource.kubernetes.io/";
    private GpuNamespaceQuota() {}
    /** 命名空间 GPU 配额的查询范围。 */
    public record Query(String clusterId, String namespace) {}
    /** 待提交的 GPU 配额变更。 */
    public record Change(String clusterId, String namespace, String namespaceUid, Long revision,
                         Map<String,BigDecimal> limits, List<String> revoke) {}
    /** 单项 GPU 资源对应的配额信息。 */
    public record Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining,
                      Long allocatable, String product, Long nominalGb) {
        public Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining, Long allocatable) {
            this(specId, resourceKey, mode, hard, used, remaining, allocatable, null, null);
        }
        public Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining) {
            this(specId, resourceKey, mode, hard, used, remaining, null);
        }
    }
    /** 命名空间 GPU 配额的整体视图。 */
    public record View(String namespaceUid, long revision, String state, String message, List<Row> rows) {}
}

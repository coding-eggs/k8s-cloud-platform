package com.coding.common.models.k8s.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

public final class GpuNamespaceQuota {
    public static final String RESOURCE_PREFIX = "deviceclass.resource.kubernetes.io/";
    private GpuNamespaceQuota() {}
    public record Query(String clusterId, String namespace) {}
    public record Change(String clusterId, String namespace, String namespaceUid, Long revision,
                         Map<String,BigDecimal> limits, List<String> revoke) {}
    public record Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining,
                      Long allocatable, String product, Long nominalGb) {
        public Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining, Long allocatable) {
            this(specId, resourceKey, mode, hard, used, remaining, allocatable, null, null);
        }
        public Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining) {
            this(specId, resourceKey, mode, hard, used, remaining, null);
        }
    }
    public record View(String namespaceUid, long revision, String state, String message, List<Row> rows) {}
}

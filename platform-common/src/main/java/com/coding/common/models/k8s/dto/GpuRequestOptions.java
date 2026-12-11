package com.coding.common.models.k8s.dto;

import java.util.Map;
import java.util.List;

/** Tenant-facing inventory with no node names, selectors, or other namespaces' limits. */
public record GpuRequestOptions(String namespaceUid, long revision, String state, List<Option> rows, Map<String,Long> totalLimits) {
    public record Option(String specId, String product, Long nominalGb, String resourceKey, String mode,
                         Long hard, Long used, Long remaining) {}
}

package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/** Effective namespace approvals and only the placement information needed to consume them. */
public record GpuWorkloadOptions(String state, List<Row> rows) {
    public record Row(String specId, String product, Long nominalGb, String resourceKey, String mode,
                      Long hard, Long used, Long remaining, List<Map<String,String>> selectors,
                      List<String> validationStatuses, List<String> officialStatuses) {}
}

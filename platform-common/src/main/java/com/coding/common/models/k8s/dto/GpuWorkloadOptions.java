package com.coding.common.models.k8s.dto;

import java.util.List;

/** Effective namespace approvals and only the placement information needed to consume them. */
public record GpuWorkloadOptions(String state, List<Row> rows, List<String> warnings) {
    /** 工作负载可选的 GPU 资源项。 */
    public record Row(String specId, String product, Long nominalGb, String resourceKey, String mode,
                      Long hard, Long used, Long remaining,
                      List<String> validationStatuses, List<String> officialStatuses) {}
}

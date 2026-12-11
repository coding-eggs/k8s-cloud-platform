package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/** Counts only. Node names, other tenants' Pod requests and resource identities stay server-side. */
public record GpuSchedulingPreview(String observedAt, int candidates, int matched, Long maxFree, Map<String,Integer> excluded,
                                   long perPod, String directBindingError, List<String> notes) {}

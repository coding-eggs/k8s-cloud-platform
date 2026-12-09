package com.coding.common.models.k8s.dto;

import java.util.List;

public record NodeDrainPreviewDTO(String observedAt, List<Workload> workloads) {
    public record Workload(String namespace, String owner, Integer readyReplicas, int affectedReady,
                           String readinessNote, List<PodImpact> pods) {}
    public record PodImpact(String name, boolean emptyDir, String skipReason, String budget, String action) {}
}

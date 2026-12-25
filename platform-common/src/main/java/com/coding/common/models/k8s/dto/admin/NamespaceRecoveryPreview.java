package com.coding.common.models.k8s.dto.admin;

import java.util.List;
import java.util.Map;

/** 展示命名空间回收前的资源占用和归属警告。 */
public record NamespaceRecoveryPreview(String uid, int pods, List<String> volumes, List<String> workloads,
        List<String> endpoints, List<String> ownershipWarnings, Map<String,List<String>> resources) {
    public NamespaceRecoveryPreview(String uid, int pods, List<String> volumes, List<String> workloads) {
        this(uid, pods, volumes, workloads, List.of(), List.of(), Map.of());
    }
}

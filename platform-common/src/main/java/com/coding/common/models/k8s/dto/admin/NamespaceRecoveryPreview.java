package com.coding.common.models.k8s.dto.admin;

import java.util.List;
import java.util.Map;

/**
 * 展示命名空间回收前的资源占用和归属警告。
 *
 * @param uid 待回收命名空间的 UID
 * @param pods Pod 数量
 * @param volumes 存储卷信息
 * @param workloads 工作负载信息
 * @param endpoints 端点信息
 * @param ownershipWarnings 资源归属警告
 * @param resources 回收涉及的资源
 */
public record NamespaceRecoveryPreview(String uid, int pods, List<String> volumes, List<String> workloads,
        List<String> endpoints, List<String> ownershipWarnings, Map<String,List<String>> resources) {
    public NamespaceRecoveryPreview(String uid, int pods, List<String> volumes, List<String> workloads) {
        this(uid, pods, volumes, workloads, List.of(), List.of(), Map.of());
    }
}

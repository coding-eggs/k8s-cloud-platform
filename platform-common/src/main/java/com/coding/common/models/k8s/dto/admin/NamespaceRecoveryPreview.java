package com.coding.common.models.k8s.dto.admin;

import io.swagger.v3.oas.annotations.media.Schema;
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
@Schema(description = "命名空间回收前的资源占用与归属检查结果")
public record NamespaceRecoveryPreview(
        @Schema(description = "待回收命名空间的 UID") String uid,
        @Schema(description = "Pod 数量") int pods,
        @Schema(description = "存储卷信息") List<String> volumes,
        @Schema(description = "工作负载信息") List<String> workloads,
        @Schema(description = "端点信息") List<String> endpoints,
        @Schema(description = "资源归属警告") List<String> ownershipWarnings,
        @Schema(description = "回收涉及的资源") Map<String,List<String>> resources) {
    /**
     * 仅用命名空间和负载信息生成回收预览，端点、归属警告和分类资源清单均为空集合。
     *
     * @param uid 待回收命名空间的 UID
     * @param pods 当前 Pod 数量
     * @param volumes 预览中的存储卷信息
     * @param workloads 预览中的工作负载信息
     */
    public NamespaceRecoveryPreview(String uid, int pods, List<String> volumes, List<String> workloads) {
        this(uid, pods, volumes, workloads, List.of(), List.of(), Map.of());
    }
}

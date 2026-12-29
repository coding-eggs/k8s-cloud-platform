package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 管理员视图的副本诊断，独立于租户共享的组件状态和功能门控。
 *
 * @param code 组件编码
 * @param issues 组件问题列表
 * @param workloads 工作负载健康信息
 */
@Schema(description = "组件的工作负载健康状态与诊断问题")
public record ComponentHealth(
        @Schema(description = "组件编码") String code,
        @Schema(description = "组件问题列表") List<Issue> issues,
        @Schema(description = "工作负载健康信息") List<Workload> workloads) {
    /**
     * 仅返回组件诊断问题，将 {@code workloads} 置为 {@code null}，以区别于已查询但未匹配到工作负载的空列表。
     *
     * @param code 被诊断的组件编码
     * @param issues 组件级诊断结果
     */
    public ComponentHealth(String code, List<Issue> issues) {
        this(code, issues, null);
    }

    /**
     * 组件健康状态查询范围。
     *
     * @param clusterId 集群标识
     * @param targets 待诊断的目标列表
     */
    @Schema(name = "ComponentHealthQuery", description = "组件健康检查的目标列表")
    public record Query(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "待诊断的目标列表") List<Target> targets) {}
    /**
     * 两个副本数均为空时按名称（或结尾 * 前缀）实时读取。传入副本数则校验已有快照。
     *
     * @param code 组件编码
     * @param namespace 命名空间名称
     * @param kind 工作负载类型
     * @param name 工作负载名称
     * @param ready 已就绪副本数
     * @param desired 期望副本数
     */
    @Schema(name = "ComponentHealthTarget", description = "组件健康检查中的目标工作负载与副本数量")
    public record Target(
            @Schema(description = "组件编码") String code,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "工作负载类型") String kind,
            @Schema(description = "工作负载名称") String name,
            @Schema(description = "已就绪副本数") Integer ready,
            @Schema(description = "期望副本数") Integer desired) {}
    /**
     * 组件关联的工作负载及其观测状态。
     *
     * @param name 工作负载名称
     * @param namespace 命名空间名称
     * @param kind 工作负载类型
     * @param ready 已就绪副本数
     * @param desired 期望副本数
     * @param issues 诊断问题列表
     */
    @Schema(name = "ComponentHealthWorkload", description = "组件关联工作负载的副本状态与诊断问题")
    public record Workload(
            @Schema(description = "工作负载名称") String name,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "工作负载类型") String kind,
            @Schema(description = "已就绪副本数") Integer ready,
            @Schema(description = "期望副本数") Integer desired,
            @Schema(description = "诊断问题列表") List<Issue> issues) {}
    /**
     * 组件诊断中发现的问题。
     *
     * @param category 问题类别
     * @param message 问题说明
     */
    @Schema(name = "ComponentHealthIssue", description = "组件健康检查中发现的单个问题")
    public record Issue(
            @Schema(description = "问题类别") String category,
            @Schema(description = "问题说明") String message) {}
}

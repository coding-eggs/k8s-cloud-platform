package com.coding.common.models.k8s.dto;

import java.util.List;

/**
 * 管理员视图的副本诊断，独立于租户共享的组件状态和功能门控。
 *
 * @param code 组件编码
 * @param issues 组件问题列表
 * @param workloads 工作负载健康信息
 */
public record ComponentHealth(String code, List<Issue> issues, List<Workload> workloads) {
    public ComponentHealth(String code, List<Issue> issues) {
        this(code, issues, null);
    }

    /**
     * 组件健康状态查询范围。
     *
     * @param clusterId 集群标识
     * @param targets 待诊断的目标列表
     */
    public record Query(String clusterId, List<Target> targets) {}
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
    public record Target(String code, String namespace, String kind, String name, Integer ready, Integer desired) {}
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
    public record Workload(String name, String namespace, String kind, Integer ready, Integer desired, List<Issue> issues) {}
    /**
     * 组件诊断中发现的问题。
     *
     * @param category 问题类别
     * @param message 问题说明
     */
    public record Issue(String category, String message) {}
}

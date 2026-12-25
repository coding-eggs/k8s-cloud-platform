package com.coding.common.models.k8s.dto;

import java.util.List;

/** 管理员视图的副本诊断，独立于租户共享的组件状态和功能门控。 */
public record ComponentHealth(String code, List<Issue> issues, List<Workload> workloads) {
    public ComponentHealth(String code, List<Issue> issues) {
        this(code, issues, null);
    }

    /** 组件健康状态查询范围。 */
    public record Query(String clusterId, List<Target> targets) {}
    /** 两个副本数均为空时按名称（或结尾 * 前缀）实时读取。传入副本数则校验已有快照。 */
    public record Target(String code, String namespace, String kind, String name, Integer ready, Integer desired) {}
    /** 组件关联的工作负载及其观测状态。 */
    public record Workload(String name, String namespace, String kind, Integer ready, Integer desired, List<Issue> issues) {}
    /** 组件诊断中发现的问题。 */
    public record Issue(String category, String message) {}
}

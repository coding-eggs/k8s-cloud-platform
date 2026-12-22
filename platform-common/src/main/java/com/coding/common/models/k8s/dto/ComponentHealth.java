package com.coding.common.models.k8s.dto;

import java.util.List;

/** 管理员视图的副本诊断，独立于租户共享的组件状态和功能门控。 */
public record ComponentHealth(String code, List<Issue> issues, List<Workload> workloads) {
    public ComponentHealth(String code, List<Issue> issues) {
        this(code, issues, null);
    }

    public record Query(String clusterId, List<Target> targets) {}
    /** 两个副本数均为空时按名称（或结尾 * 前缀）实时读取。传入副本数则校验已有快照。 */
    public record Target(String code, String namespace, String kind, String name, Integer ready, Integer desired) {}
    public record Workload(String name, String namespace, String kind, Integer ready, Integer desired, List<Issue> issues) {}
    public record Issue(String category, String message) {}
}

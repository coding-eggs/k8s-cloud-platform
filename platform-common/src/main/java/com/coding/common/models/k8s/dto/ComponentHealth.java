package com.coding.common.models.k8s.dto;

import java.util.List;

/** 管理员视图的副本诊断，独立于租户共享的组件状态和功能门控。 */
public record ComponentHealth(String code, List<Issue> issues) {
    public record Query(String clusterId, List<Target> targets) {}
    public record Target(String code, String namespace, String kind, String name, Integer ready, Integer desired) {}
    public record Issue(String category, String message) {}
}

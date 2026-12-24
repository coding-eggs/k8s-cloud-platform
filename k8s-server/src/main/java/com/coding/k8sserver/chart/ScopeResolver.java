package com.coding.k8sserver.chart;

/** 把渲染结果里的 {@code apiVersion + kind} 映射到作用域。纯函数，便于单测。 */
@FunctionalInterface
public interface ScopeResolver {
    /**
     * 根据 API 版本和资源种类确定资源作用域。
     *
     * @param apiVersion Kubernetes API 版本
     * @param kind 类型
     * @return 资源作用域
     */
    Scope scopeOf(String apiVersion, String kind);
}

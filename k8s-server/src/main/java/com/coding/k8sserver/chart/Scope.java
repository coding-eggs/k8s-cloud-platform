package com.coding.k8sserver.chart;

/** Helm 清单中资源的作用域。无法判定时由清单检查器按严格模式配置处理。 */
public enum Scope {
    /** 资源属于命名空间。清单显式指定的命名空间与部署目标不一致时阻止部署。 */
    NAMESPACED,
    /** 资源作用于整个集群，严格模式下阻止部署，非严格模式下提示风险。 */
    CLUSTER,
    /** 无法确认资源作用域。严格模式下阻止部署，非严格模式下记录警告。 */
    UNKNOWN
}

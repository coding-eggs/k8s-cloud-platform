package com.coding.common.security;

import java.util.Collection;
import java.util.Set;

/** 回收入口和后台操作共用同一组系统空间。部署环境还可追加保护名单。 */
public final class NamespaceProtection {
    private NamespaceProtection() {}

    private static final Set<String> SYSTEM = Set.of("default", "platform-system", "calico-apiserver",
            "calico-system", "cert-manager", "harbor", "istio-system", "monitor", "opentelemetry-operator-system",
            "operators", "platform-middleware-system", "platform-storage", "tekton-operator", "tekton-pipelines",
            "tigera-operator", "gpu-operator");

    /**
     * 判断命名空间是否在保护范围内。
     *
     * @param name 目标名称
     */
    public static boolean protectedSpace(String name, Collection<String> additional) {
        return name == null || name.isBlank() || name.startsWith("kube-") || SYSTEM.contains(name)
                || (additional != null && additional.contains(name));
    }
}

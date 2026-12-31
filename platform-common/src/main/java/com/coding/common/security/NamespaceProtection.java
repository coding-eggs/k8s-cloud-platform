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
     * @param name 待判断的命名空间名称，空白或缺失时也按受保护处理
     * @param additional 内置保护规则之外需要额外保护的命名空间名称集合，可为空
     */
    public static boolean protectedSpace(String name, Collection<String> additional) {
        return name == null || name.isBlank() || name.startsWith("kube-") || SYSTEM.contains(name)
                || (additional != null && additional.contains(name));
    }
}

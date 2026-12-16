package com.coding.common.models.k8s.dto;

import java.util.List;

/** 每行对应配置中的一条 Webhook。只展示回调地址摘要，不透传原始 URL、路径、CA 或注解。 */
public record AdmissionWebhookDTO(
        String type, String configuration, String name, String uid, String resourceVersion,
        boolean paused, boolean protectedHook, String createdAt, String managedBy, String owner,
        String releaseName, String releaseNamespace, String component, String controller, String controllerGroup,
        ExtensionSourceDTO serviceSource, String gpuNamespace,
        String target, String status, String failurePolicy, int timeoutSeconds, String matchPolicy,
        String namespaceSelector, String objectSelector, List<String> conditions, List<Rule> rules) {
    public enum Action { UPDATE, PAUSE, RESUME, CLEANUP }
    public record Request(String clusterId, String type, String configuration, String name,
                          String uid, String resourceVersion, Action action, String failurePolicy,
                          Integer timeoutSeconds, String confirmation) {}
    public record Preview(String yaml, List<String> namespaces, boolean clusterScope, int hookCount) {}
    public record Rule(List<String> operations, List<String> apiGroups, List<String> apiVersions,
                       List<String> resources, String scope) {}
}

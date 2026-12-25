package com.coding.common.models.k8s.dto;

import java.util.List;

/** 每行对应配置中的一条 Webhook。只展示回调地址摘要，不透传原始 URL、路径、CA 或注解。 */
public record AdmissionWebhookDTO(
        String type, String configuration, String name, String uid, String resourceVersion,
        boolean paused, String createdAt, String managedBy, String owner,
        String releaseName, String releaseNamespace, String component, String controller, String controllerGroup,
        ExtensionSourceDTO serviceSource,
        String target, String status, String failurePolicy, int timeoutSeconds, String matchPolicy,
        String namespaceSelector, String objectSelector, List<String> conditions, List<Rule> rules) {
    /** 准入 Webhook 维护操作类型。 */
    public enum Action { UPDATE, PAUSE, RESUME, CLEANUP }
    /** 定位待维护的 Webhook 并描述请求的变更。 */
    public record Request(String clusterId, String type, String configuration, String name,
                          String uid, String resourceVersion, Action action, String failurePolicy,
                          Integer timeoutSeconds, String confirmation) {}
    /** 提交变更前展示的影响信息。 */
    public record Preview(String yaml, List<String> namespaces, boolean clusterScope, int hookCount) {}
    /** 准入规则的匹配条件。 */
    public record Rule(List<String> operations, List<String> apiGroups, List<String> apiVersions,
                       List<String> resources, String scope) {}
}

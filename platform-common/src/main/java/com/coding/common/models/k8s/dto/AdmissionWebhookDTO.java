package com.coding.common.models.k8s.dto;

import java.util.List;

/**
 * 每行对应配置中的一条 Webhook。只展示回调地址摘要，不透传原始 URL、路径、CA 或注解。
 *
 * @param type Webhook 类型
 * @param configuration 所属配置名称
 * @param name Webhook 名称
 * @param uid 配置资源 UID
 * @param resourceVersion 资源版本号
 * @param paused 是否已暂停
 * @param createdAt 创建时间
 * @param managedBy 资源管理方
 * @param owner 归属信息
 * @param releaseName Helm 发布名称
 * @param releaseNamespace Helm 发布命名空间
 * @param component 关联组件
 * @param controller 控制器
 * @param controllerGroup 控制器所属组
 * @param serviceSource 后端服务来源
 * @param target 调用目标
 * @param status 后端状态
 * @param failurePolicy 调用失败策略
 * @param timeoutSeconds 调用超时秒数
 * @param matchPolicy 匹配策略
 * @param namespaceSelector 命名空间选择器
 * @param objectSelector 对象选择器
 * @param conditions 匹配条件
 * @param rules 准入规则
 */
public record AdmissionWebhookDTO(
        String type, String configuration, String name, String uid, String resourceVersion,
        boolean paused, String createdAt, String managedBy, String owner,
        String releaseName, String releaseNamespace, String component, String controller, String controllerGroup,
        ExtensionSourceDTO serviceSource,
        String target, String status, String failurePolicy, int timeoutSeconds, String matchPolicy,
        String namespaceSelector, String objectSelector, List<String> conditions, List<Rule> rules) {
    /** 准入 Webhook 维护操作类型。 */
    public enum Action { UPDATE, PAUSE, RESUME, CLEANUP }
    /**
     * 定位待维护的 Webhook 并描述请求的变更。
     *
     * @param clusterId 集群标识
     * @param type Webhook 类型
     * @param configuration 配置名称
     * @param name Webhook 名称
     * @param uid 用于核对配置身份的 UID
     * @param resourceVersion 资源版本号
     * @param action 维护操作
     * @param failurePolicy 调用失败策略
     * @param timeoutSeconds 调用超时秒数
     * @param confirmation 操作确认信息
     */
    public record Request(String clusterId, String type, String configuration, String name,
                          String uid, String resourceVersion, Action action, String failurePolicy,
                          Integer timeoutSeconds, String confirmation) {}
    /**
     * 提交变更前展示的影响信息。
     *
     * @param yaml 配置的 YAML 内容
     * @param namespaces 涉及的命名空间
     * @param clusterScope 是否涉及集群级资源
     * @param hookCount 配置中的 Webhook 数量
     */
    public record Preview(String yaml, List<String> namespaces, boolean clusterScope, int hookCount) {}
    /**
     * 准入规则的匹配条件。
     *
     * @param operations 匹配的操作
     * @param apiGroups 匹配的 API 组
     * @param apiVersions 匹配的 API 版本
     * @param resources 匹配的资源
     * @param scope 资源作用域
     */
    public record Rule(List<String> operations, List<String> apiGroups, List<String> apiVersions,
                       List<String> resources, String scope) {}
}

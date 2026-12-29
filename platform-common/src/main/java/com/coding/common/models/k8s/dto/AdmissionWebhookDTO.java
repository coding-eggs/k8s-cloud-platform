package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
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
@Schema(description = "单条准入 Webhook 的匹配规则、调用目标与状态")
public record AdmissionWebhookDTO(
        @Schema(description = "Webhook 类型") String type,
        @Schema(description = "所属配置名称") String configuration,
        @Schema(description = "Webhook 名称") String name,
        @Schema(description = "配置资源 UID") String uid,
        @Schema(description = "资源版本号") String resourceVersion,
        @Schema(description = "是否已暂停") boolean paused,
        @Schema(description = "创建时间") String createdAt,
        @Schema(description = "资源管理方") String managedBy,
        @Schema(description = "归属信息") String owner,
        @Schema(description = "Helm 发布名称") String releaseName,
        @Schema(description = "Helm 发布命名空间") String releaseNamespace,
        @Schema(description = "关联组件") String component,
        @Schema(description = "控制器") String controller,
        @Schema(description = "控制器所属组") String controllerGroup,
        @Schema(description = "后端服务来源") ExtensionSourceDTO serviceSource,
        @Schema(description = "调用目标") String target,
        @Schema(description = "后端状态") String status,
        @Schema(description = "调用失败策略") String failurePolicy,
        @Schema(description = "调用超时秒数") int timeoutSeconds,
        @Schema(description = "匹配策略") String matchPolicy,
        @Schema(description = "命名空间选择器") String namespaceSelector,
        @Schema(description = "对象选择器") String objectSelector,
        @Schema(description = "匹配条件") List<String> conditions,
        @Schema(description = "准入规则") List<Rule> rules) {
    /** 准入 Webhook 维护操作类型。 */
    public enum Action {
        /** 更新选中 Webhook 的调用失败策略和超时秒数。 */
        UPDATE,
        /** 添加始终不匹配的条件，暂时跳过该 Webhook 并保留原有规则。 */
        PAUSE,
        /** 仅移除平台添加的停用条件，保留其他匹配条件。 */
        RESUME,
        /** 再次确认后端 Service 缺失后移除该条目。若它是最后一条，则删除整个 Webhook 配置。 */
        CLEANUP
    }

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
    @Schema(name = "AdmissionWebhookRequest", description = "准入 Webhook 的维护操作与目标配置")
    public record Request(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "Webhook 类型") String type,
            @Schema(description = "配置名称") String configuration,
            @Schema(description = "Webhook 名称") String name,
            @Schema(description = "用于核对配置身份的 UID") String uid,
            @Schema(description = "资源版本号") String resourceVersion,
            @Schema(description = "维护操作") Action action,
            @Schema(description = "调用失败策略") String failurePolicy,
            @Schema(description = "调用超时秒数") Integer timeoutSeconds,
            @Schema(description = "操作确认信息") String confirmation) {}
    /**
     * 提交变更前展示的影响信息。
     *
     * @param yaml 配置的 YAML 内容
     * @param namespaces 涉及的命名空间
     * @param clusterScope 是否涉及集群级资源
     * @param hookCount 配置中的 Webhook 数量
     */
    @Schema(name = "AdmissionWebhookPreview", description = "准入 Webhook 变更内容及影响范围预览")
    public record Preview(
            @Schema(description = "配置的 YAML 内容") String yaml,
            @Schema(description = "涉及的命名空间") List<String> namespaces,
            @Schema(description = "是否涉及集群级资源") boolean clusterScope,
            @Schema(description = "配置中的 Webhook 数量") int hookCount) {}
    /**
     * 准入规则的匹配条件。
     *
     * @param operations 匹配的操作
     * @param apiGroups 匹配的 API 组
     * @param apiVersions 匹配的 API 版本
     * @param resources 匹配的资源
     * @param scope 资源作用域
     */
    @Schema(name = "AdmissionWebhookRule", description = "准入 Webhook 匹配的操作、资源和作用域")
    public record Rule(
            @Schema(description = "匹配的操作") List<String> operations,
            @Schema(description = "匹配的 API 组") List<String> apiGroups,
            @Schema(description = "匹配的 API 版本") List<String> apiVersions,
            @Schema(description = "匹配的资源") List<String> resources,
            @Schema(description = "资源作用域") String scope) {}
}

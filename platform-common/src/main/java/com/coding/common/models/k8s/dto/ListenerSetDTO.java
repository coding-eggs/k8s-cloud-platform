package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * ListenerSet DTO（{@code gateway.networking.k8s.io/v1}，<b>命名空间级</b>、租户域，<b>只读</b>）。
 * <p>端点走 k8s-server {@code /listener-sets}（{@code AbstractNamespacedResourceController} → 分配表三元组边界）。
 * 写操作在 Operations 层就拒绝：平台自己的 {@code platform-ingress} 由应用发布按端口分配表整份重算，
 * 页面改了也会被下一次同步覆盖；用户自建的 ListenerSet 平台只展示、不管理。
 *
 * <p>{@link #owners} / {@link #platformManaged} 由 platform-api 补全，k8s-server 不填。
 */
@Schema(description = "网关监听器集合 ListenerSet 的配置与状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class ListenerSetDTO extends BaseResources {

    /** spec.parentRef.namespace（缺省 = ListenerSet 自己的命名空间） */
    @Schema(description = "spec.parentRef.namespace（缺省 = ListenerSet 自己的命名空间）")
    private String parentNamespace;

    /** spec.parentRef.name：挂到哪个 Gateway */
    @Schema(description = "spec.parentRef.name：挂到哪个 Gateway")
    private String parentName;

    /** spec.listeners */
    @Schema(description = "监听器列表")
    private List<Listener> listeners;

    /** status.conditions（Accepted / Programmed） */
    @Schema(description = "状态条件")
    private List<ConditionDTO> conditions;

    /** status.listeners：各 listener 的 attachedRoutes / conditions */
    @Schema(description = "status.listeners：各 listener 的 attachedRoutes / conditions")
    private List<ListenerStatus> listenerStatuses;

    /** 创建时间（ISO-8601） */
    @Schema(description = "创建时间（ISO-8601）")
    private String creationTime;

    /** 是否平台维护（命名空间网关端口的 {@code platform-ingress}）—— platform-api 补全 */
    @Schema(description = "是否平台维护（命名空间网关端口的 platform-ingress）")
    private Boolean platformManaged;

    /** 平台维护的 ListenerSet：每条 listener 属于哪个应用 / 服务 —— platform-api 补全 */
    @Schema(description = "平台维护的 ListenerSet：每条 listener 属于哪个应用 / 服务")
    private List<ListenerOwner> owners;

    /** 监听器集合中的配置项。 */
    @Data
    @Schema(name = "ListenerSetListener", description = "监听器集合中的单个监听器配置")
    public static class Listener {
        @Schema(description = "监听器名称")
        private String name;
        @Schema(description = "主机名")
        private String hostname;
        @Schema(description = "监听端口")
        private Integer port;
        @Schema(description = "监听协议")
        private String protocol;
    }

    /** 对应监听器的实际状态。 */
    @Data
    @Schema(name = "ListenerSetListenerStatus", description = "监听器集合中的单个监听器运行状态")
    public static class ListenerStatus {
        @Schema(description = "监听器名称")
        private String name;
        /** 已挂载到本 listener 的 Route 数 */
        @Schema(description = "已挂载到本 listener 的 Route 数")
        private Integer attachedRoutes;
        @Schema(description = "监听器状态条件")
        private List<ConditionDTO> conditions;
    }

    /**
     * listener → 端口分配表里的归属。appId 为空 = 分配表里没有这个端口（残留 listener）。
     * appName 为空而 appId 有值 = 应用已不在（只显示端口）。
     */
    @Schema(description = "监听器端口与所属应用的对应关系")
    @Data
    public static class ListenerOwner {
        @Schema(description = "监听器名称")
        private String listenerName;
        @Schema(description = "监听端口")
        private Integer port;
        @Schema(description = "应用标识")
        private String appId;
        @Schema(description = "端口所属应用名称")
        private String appName;
        @Schema(description = "服务键")
        private String serviceKey;
        /** APP / MIDDLEWARE：MIDDLEWARE 时 appId = 实例 id、appName = 实例名、serviceKey = 端点 key */
        @Schema(description = "APP / MIDDLEWARE：MIDDLEWARE 时 appId = 实例 id、appName = 实例名、serviceKey = 端点 key")
        private String ownerKind;
    }

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/listener-sets";
    }
}

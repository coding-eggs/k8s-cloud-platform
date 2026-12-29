package com.coding.k8sserver.components;

/**
 * 控制器和 WebSocket 处理器通过 {@link AccessBoundaryAware} 声明访问边界。
 * 同一路径前缀可以包含不同权限的端点，授权时以目标处理器的声明为准。
 * 例如资源配额属于命名空间，管理接口仍要求平台身份。
 */
public enum AccessBoundary {

    /**
     * 身份认证通过后还须持有 {@code PLATFORM_SCOPE}。执行身份切入租户后，
     * 即使令牌中仍有平台角色，{@link ExecutionIdentity} 也不会授予该权限。
     */
    PLATFORM,

    /**
     * 通过认证后由处理器核对访问范围。例如命名空间资源通过 {@link ResourceAccessResolver}
     * 区分平台和租户身份，租户访问还需核对集群及命名空间的分配记录。
     */
    TENANT,

    /**
     * 入口仍要求身份认证，具体可访问的资源范围由上游 platform-api 限定。
     * 例如租户查询持久卷时需核对卷与 PVC 的绑定关系，获取 GatewayClass 引用候选时需核对集群分配。
     */
    UPSTREAM
}

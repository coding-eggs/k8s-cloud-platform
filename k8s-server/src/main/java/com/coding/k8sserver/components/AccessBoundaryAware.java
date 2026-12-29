package com.coding.k8sserver.components;

import org.springframework.web.method.HandlerMethod;

/**
 * 由 k8s-server 的 controller / WebSocket handler 实现，声明自己的访问边界。
 *
 * <p>两个资源基类已给出默认值（{@code AbstractClusterResourceController → PLATFORM}、
 * {@code AbstractNamespacedResourceController → TENANT}），无基类的 controller 直接实现本接口。
 * {@link BoundaryAuthorizationManager} 按顺序查找匹配请求的 HandlerMapping，
 * 从控制器实例或解开装饰器后的 WebSocket 处理器读取声明。
 *
 * <p>集群级资源基类通过 {@link ResourceAccessResolver} 检查集群是否已注册，
 * 不会按命名空间核对租户归属。入口仍需读取端点声明，防止租户身份访问平台专用资源。
 *
 * <p>读不到声明时判定的处理见 {@code BoundaryAuthorizationManager}：<b>拒绝</b>（fail-closed，
 * 不静默放行）—— 未分类的 handler 会对所有人 403，包括平台管理员，因此不会被忽略。
 */
public interface AccessBoundaryAware {

    /**
     * 声明当前请求处理器的授权范围。
     *
     * @return 端点授权检查使用的访问边界
     */
    AccessBoundary accessBoundary();

    /**
     * 从任意 handler 对象读边界声明；未实现本接口返回 {@code null}（调用方据此 fail-closed）。
     * <p>
     * {@link HandlerMethod} 传它的 {@code getBean()}（而不是 {@code getBeanType()}）—— bean 是实例，
     * 基类上的接口实现天然被继承，CGLIB/JDK 代理也不影响 {@code instanceof}。
     */
    static AccessBoundary boundaryOf(Object handler) {
        return handler instanceof AccessBoundaryAware aware ? aware.accessBoundary() : null;
    }
}

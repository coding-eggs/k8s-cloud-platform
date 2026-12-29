package com.coding.k8sserver.components;

import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.socket.server.support.WebSocketHttpRequestHandler;

import java.util.List;
import java.util.function.Supplier;

/**
 * 先排除未认证和匿名身份，再按目标处理器声明的 {@link AccessBoundary} 进行入口授权。
 *
 * <table>
 *   <tr><th>声明</th><th>本类的动作</th></tr>
 *   <tr><td>{@link AccessBoundary#PLATFORM}</td><td>要求 token 持有
 *       {@link PlatformJwtAuthenticationConverter#PLATFORM_SCOPE_AUTHORITY}，否则 403</td></tr>
 *   <tr><td>{@link AccessBoundary#TENANT}</td><td>由处理器复核，命名空间资源通过
 *       {@link ResourceAccessResolver} 核对身份和分配关系并选择客户端</td></tr>
 *   <tr><td>{@link AccessBoundary#UPSTREAM}</td><td>由上游服务限定访问范围，例如持久卷和网关类引用查询</td></tr>
 * </table>
 *
 * <p>匹配到处理器却读不到声明时拒绝请求，包括平台管理员的请求。
 * 没有匹配的处理器时交给 MVC 处理，以保留 404、405 等原有响应。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BoundaryAuthorizationManager implements AuthorizationManager<RequestAuthorizationContext> {

    /**
     * 全部 {@link HandlerMapping} bean（Spring 按 {@code @Order} 排序注入，与 MVC 的匹配顺序一致）。
     * 不注入 {@code HandlerMappingIntrospector}：直接遍历少一层自动配置依赖，且能逐条吞掉
     * "这条 mapping 不认这个请求"的异常（如 POST 打到只支持 GET 的路径会抛 405）。
     */
    private final List<HandlerMapping> handlerMappings;

    /** 按端点声明及当前身份判定是否允许进入执行面。 */
    @Override
    public AuthorizationResult authorize(Supplier<? extends Authentication> authSupplier,
                                         RequestAuthorizationContext ctx) {
        Authentication auth = authSupplier.get();
        // AnonymousAuthenticationToken.isAuthenticated() 恒为 true（AnonymousAuthenticationFilter 默认开启），
        // 必须显式排除，否则未登录会走完下面的放行分支。
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            return new AuthorizationDecision(false);
        }

        Object target = resolveTarget(ctx);
        if (target == null) {
            // 没有 handler 认这个请求：不在这里拒（否则 404/405 会变成 403）
            return new AuthorizationDecision(true);
        }

        AccessBoundary boundary = AccessBoundaryAware.boundaryOf(target);
        if (boundary == null) {
            log.error("[K8S] {} 未声明 AccessBoundary，拒绝（fail-closed）。"
                            + "新增 controller / WebSocket handler 必须实现 AccessBoundaryAware：{} {}",
                    target.getClass().getName(), ctx.getRequest().getMethod(), ctx.getRequest().getRequestURI());
            return new AuthorizationDecision(false);
        }
        if (boundary != AccessBoundary.PLATFORM) {
            return new AuthorizationDecision(true);
        }

        boolean platformSide = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY::equals);
        if (!platformSide) {
            log.warn("[K8S] Blocked: 调用方 {} 无平台侧身份（未获得当前平台视图授权），"
                            + "访问平台侧端点 {} {}", auth.getName(),
                    ctx.getRequest().getMethod(), ctx.getRequest().getRequestURI());
        }
        return new AuthorizationDecision(platformSide);
    }

    /**目标 handler（去掉包装）：{@code HandlerMethod} → 其 controller bean；
     *  WebSocket → 绕过 {@link WebSocketHttpRequestHandler} 与装饰器链取到真正的 handler。 */
    private Object resolveTarget(RequestAuthorizationContext ctx) {
        for (HandlerMapping mapping : handlerMappings) {
            HandlerExecutionChain chain;
            try {
                chain = mapping.getHandler(ctx.getRequest());
            } catch (Exception e) {
                // 该 mapping 不认这个请求（方法不支持 / 媒体类型不支持等），继续试下一个
                log.debug("[K8S] HandlerMapping {} 未匹配 {} {}: {}",
                        mapping.getClass().getSimpleName(), ctx.getRequest().getMethod(),
                        ctx.getRequest().getRequestURI(), e.getMessage());
                continue;
            }
            if (chain == null || chain.getHandler() == null) {
                continue;
            }
            Object handler = chain.getHandler();
            if (handler instanceof HandlerMethod handlerMethod) {
                return handlerMethod.getBean();
            }
            if (handler instanceof WebSocketHttpRequestHandler wsHandler) {
                // 必须剥装饰器链：WebSocketHandlerRegistry 注册的 handler 会被
                // WebSocketHandlerDecoratorFactory（默认 ExceptionWebSocketHandlerDecoratorFactory）包一层，
                // 只认最外层就读不到 AccessBoundaryAware 声明 → 握手被 403。
                return WebSocketHandlerDecorator.unwrap(wsHandler.getWebSocketHandler());
            }
            return handler;
        }
        return null;
    }
}

package com.coding.k8sserver.configs;

import com.coding.k8sserver.components.ExecutionIdentity;
import org.springframework.http.HttpStatus;
import com.coding.k8sserver.components.PodExecWebSocketHandler;
import com.coding.common.components.permission.PodTerminalRoute;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/** 注册 WebSocket 处理器及其握手配置。 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final PodExecWebSocketHandler podExecWebSocketHandler;
    private final ExecutionIdentity identity;

    /** 注册终端连接路径及握手处理器。 */
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        for (PodTerminalRoute route : PodTerminalRoute.values()) {
            registry.addHandler(podExecWebSocketHandler, route.path())
                    .addInterceptors(new SecurityContextHandshakeInterceptor(route, identity))
                    .setAllowedOriginPatterns("*");
        }
    }

    /**
握手期（HTTP 请求线程，SecurityContext 尚在）把 Authentication 存入 session attributes；
     *  afterConnectionEstablished 在 WS worker 线程执行、thread-local 已空，只能从 attributes 取身份。
     *
     * @param route 握手匹配的路由
     * @param identity 握手身份信息
     */
    record SecurityContextHandshakeInterceptor(PodTerminalRoute route, ExecutionIdentity identity) implements HandshakeInterceptor {
        /** 握手时再次核对当前认证信息，再传递给终端会话。 */
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler wsHandler, Map<String, Object> attributes) {
            // 用本次终端路由要求的权限复核握手身份，只有通过后才将身份交给会话线程。
            Authentication auth = identity.recheck(SecurityContextHolder.getContext().getAuthentication(), route.permission());
            if (auth == null) {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }
            attributes.put("terminalRoute", route);
            attributes.put(PodExecWebSocketHandler.ATTR_AUTH, auth);
            return true;
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Exception exception) {
        }
    }
}

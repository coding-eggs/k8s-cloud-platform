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

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final PodExecWebSocketHandler podExecWebSocketHandler;
    private final ExecutionIdentity identity;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        for (PodTerminalRoute route : PodTerminalRoute.values()) {
            registry.addHandler(podExecWebSocketHandler, route.path())
                    .addInterceptors(new SecurityContextHandshakeInterceptor(route, identity))
                    .setAllowedOriginPatterns("*");
        }
    }

    /**握手期（HTTP 请求线程，SecurityContext 尚在）把 Authentication 存入 session attributes；
     *  afterConnectionEstablished 在 WS worker 线程执行、thread-local 已空，只能从 attributes 取身份。 */
    record SecurityContextHandshakeInterceptor(PodTerminalRoute route, ExecutionIdentity identity) implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler wsHandler, Map<String, Object> attributes) {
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

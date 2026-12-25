package com.coding.platformapi.configs;

import com.coding.platformapi.components.PodExecRelayHandler;
import com.coding.platformapi.components.PodExecHandshakeInterceptor;
import com.coding.common.components.permission.PodTerminalRoute;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/** 注册 WebSocket 处理器及其握手配置。 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final PodExecRelayHandler podExecRelayHandler;

    private final PodExecHandshakeInterceptor authorization;

    /** 注册终端连接路径及握手处理器。 */
    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        for (PodTerminalRoute route : PodTerminalRoute.values()) {
            registry.addHandler(podExecRelayHandler, route.path())
                    .addInterceptors(authorization.forRoute(route))
                    .setAllowedOriginPatterns("*");
        }
    }

}

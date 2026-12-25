package com.coding.platformapi.configs;

import com.coding.platformapi.components.PodExecRelayHandler;
import com.coding.platformapi.components.PodExecHandshakeInterceptor;
import com.coding.common.components.permission.PodTerminalRoute;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final PodExecRelayHandler podExecRelayHandler;

    private final PodExecHandshakeInterceptor authorization;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        for (PodTerminalRoute route : PodTerminalRoute.values()) {
            registry.addHandler(podExecRelayHandler, route.path())
                    .addInterceptors(authorization.forRoute(route))
                    .setAllowedOriginPatterns("*");
        }
    }

}

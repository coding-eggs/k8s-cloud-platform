package com.coding.platformapi.middleware;

import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.Line;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.middleware.MiddlewareExposure.Endpoint;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

import static com.coding.platformapi.middleware.MiddlewareConnections.credential;
import static com.coding.platformapi.middleware.MiddlewareConnections.host;
import static com.coding.platformapi.middleware.MiddlewareConnections.line;
import static com.coding.platformapi.middleware.MiddlewareConnections.svc;
import static com.coding.platformapi.middleware.MiddlewareConnections.view;

/** RabbitMQ 同时展示 AMQP 和管理台，应用默认使用 AMQP。 */
@Component("rabbitmq")
public final class RabbitmqProductHandler implements MiddlewareProductHandler {
    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String name = instance.getName();
        String ns = instance.getNamespace();
        List<Line> endpoints = List.of(
                line("AMQP", svc(ns, name, 5672)),
                line("管理台", svc(ns, name, 15672)));
        List<Line> credentials = List.of(line("用户名/密码", "Secret " + name + "-default-user，键 username / password"));
        // 默认账号由 Operator 创建，应用依赖只保留 Secret 引用。
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, name), 5672)
                .secret(credential(instance, false), "username", "password").build();
        return view(instance, endpoints, credentials, MiddlewareConnections.CLUSTER_NOTE, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        String name = instance.getName();
        return MiddlewareExposure.supported(
                new Endpoint("amqp", "AMQP", name, 5672, "TCP"),
                new Endpoint("management", "管理台", name, 15672, "HTTP"));
    }
}

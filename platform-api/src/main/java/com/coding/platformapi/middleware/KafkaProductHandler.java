package com.coding.platformapi.middleware;

import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.Line;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

import static com.coding.platformapi.middleware.MiddlewareConnections.host;
import static com.coding.platformapi.middleware.MiddlewareConnections.line;
import static com.coding.platformapi.middleware.MiddlewareConnections.svc;
import static com.coding.platformapi.middleware.MiddlewareConnections.view;

/** Kafka 提供集群内的 Bootstrap 地址，当前端口池无法为每个 broker 配置通告地址。 */
@Component("kafka")
public final class KafkaProductHandler implements MiddlewareProductHandler {
    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String bootstrap = instance.getName() + "-kafka-bootstrap";
        String ns = instance.getNamespace();
        List<Line> endpoints = List.of(line("Bootstrap（PLAINTEXT）", svc(ns, bootstrap, 9092)));
        // 应用注入保留未认证的 Bootstrap 地址，不改用账号管理的 SCRAM 监听器。
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, bootstrap), 9092).build();
        String note = "监听器是集群内 PLAINTEXT，无认证；客户端 bootstrap.servers 填上面的地址。";
        return view(instance, endpoints, List.of(), note, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        return MiddlewareExposure.unsupported("Kafka 客户端连上 bootstrap 后会改连各 broker 通告的地址，"
                + "需要每个 broker 单独一个对外端口并改 listener 配置，暂不支持对外暴露");
    }
}

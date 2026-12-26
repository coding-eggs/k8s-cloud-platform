package com.coding.platformapi.middleware;

import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.Line;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.middleware.MiddlewareExposure.Endpoint;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.middleware.MiddlewareConnections.credential;
import static com.coding.platformapi.middleware.MiddlewareConnections.host;
import static com.coding.platformapi.middleware.MiddlewareConnections.line;
import static com.coding.platformapi.middleware.MiddlewareConnections.svc;
import static com.coding.platformapi.middleware.MiddlewareConnections.view;

/** Redis 将部署模式映射到主地址和只读地址。只有单机模式支持平台对外暴露。 */
@Component("redis")
public final class RedisProductHandler implements MiddlewareProductHandler {
    @Override
    public boolean requiresStorage(MiddlewareCreateRequest request) {
        return request.getStorageSize() != null && !request.getStorageSize().trim().isEmpty();
    }

    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String name = instance.getName();
        String ns = instance.getNamespace();
        List<Line> endpoints = new ArrayList<>();
        // 结构化连接使用主库或主分片，页面另列只读和哨兵地址。
        String primary = switch (instance.getMode() == null ? "" : instance.getMode()) {
            case "SENTINEL" -> {
                endpoints.add(line("主库（读写）", svc(ns, name + "-master", 6379)));
                endpoints.add(line("从库（只读）", svc(ns, name + "-replica", 6379)));
                endpoints.add(line("哨兵", svc(ns, name + "-sentinel", 26379)));
                yield name + "-master";
            }
            case "CLUSTER" -> {
                endpoints.add(line("读写（任一主分片）", svc(ns, name + "-leader", 6379)));
                endpoints.add(line("只读（从节点）", svc(ns, name + "-follower", 6379)));
                yield name + "-leader";
            }
            default -> {
                endpoints.add(line("节点", svc(ns, name, 6379)));
                yield name;
            }
        };
        List<Line> credentials = List.of(line("密码", "Secret " + name + "-credentials，键 password"));
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, primary), 6379)
                .secret(credential(instance, false), null, "password").build();
        return view(instance, endpoints, credentials, MiddlewareConnections.CLUSTER_NOTE, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        String mode = instance.getMode() == null ? "" : instance.getMode();
        if ("SENTINEL".equals(mode) || "CLUSTER".equals(mode)) {
            return MiddlewareExposure.unsupported("Redis 哨兵 / 集群模式会把客户端引到 Pod IP（哨兵返回主节点地址、"
                    + "集群模式 MOVED 重定向），集群外连不上，暂不支持对外暴露；单机模式可以");
        }
        return MiddlewareExposure.supported(new Endpoint("main", "节点", instance.getName(), 6379, "TCP"));
    }
}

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

/** PostgreSQL 提供读写和只读两个入口。应用依赖默认使用主库和 Operator 生成的账号。 */
@Component("postgresql")
public final class PostgresqlProductHandler implements MiddlewareProductHandler {
    private static final int PORT = 5432;

    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String name = instance.getName();
        String ns = instance.getNamespace();
        List<Line> endpoints = List.of(
                line("读写（主）", svc(ns, name + "-rw", PORT)),
                line("只读（备）", svc(ns, name + "-ro", PORT)));
        List<Line> credentials = List.of(line("用户名/密码", "Secret " + name + "-app，键 username / password"));
        // 应用依赖只注入主库地址，读副本仍在连接页单独列出。
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, name + "-rw"), PORT)
                .secret(credential(instance, false), "username", "password").build();
        return view(instance, endpoints, credentials, MiddlewareConnections.CLUSTER_NOTE, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        String name = instance.getName();
        return MiddlewareExposure.supported(
                new Endpoint("rw", "读写（主）", name + "-rw", PORT, "TCP"),
                new Endpoint("ro", "只读（备）", name + "-ro", PORT, "TCP"));
    }
}

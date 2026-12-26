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

/** MySQL 通过 HAProxy 的不同端口区分读写和只读，默认连接使用 root 凭据。 */
@Component("mysql")
public final class MysqlProductHandler implements MiddlewareProductHandler {
    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String name = instance.getName();
        String ns = instance.getNamespace();
        String proxy = name + "-haproxy";
        List<Line> endpoints = List.of(
                line("读写（HAProxy）", svc(ns, proxy, 3306)),
                line("只读（HAProxy）", svc(ns, proxy, 3307)));
        List<Line> credentials = List.of(line("账号", "Secret " + name + "-secrets（Operator 生成，root 等用户）"));
        // 应用默认连接读写端口，用户名固定，密码从 Operator 的 Secret 引用。
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, proxy), 3306)
                .secret(credential(instance, false), null, "root").extra(Map.of("username", "root")).build();
        return view(instance, endpoints, credentials, MiddlewareConnections.CLUSTER_NOTE, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        String proxy = instance.getName() + "-haproxy";
        return MiddlewareExposure.supported(
                new Endpoint("rw", "读写（HAProxy）", proxy, 3306, "TCP"),
                new Endpoint("ro", "只读（HAProxy）", proxy, 3307, "TCP"));
    }
}

package com.coding.platformapi.security;

import com.coding.common.components.permission.PermissionCrossCheck.Endpoint;
import com.coding.common.components.permission.PodTerminalRoute;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 枚举主 MVC 映射的全部活端点（无 method 条件 → {@code "*"}）。核账本身（{@code PermissionCrossCheck}）在
 * platform-common，是纯逻辑；这一步依赖 webmvc，故留在各服务里。
 * 启动交叉校验（PermissionCrossCheckRunner）与权限点管理写前校验共用同一语义。
 */
public final class MvcEndpoints {

    private MvcEndpoints() {}

    /** 从当前运行的 MVC 路由提取接口信息。 */
    public static List<Endpoint> live(RequestMappingHandlerMapping handlerMapping) {
        List<Endpoint> eps = new ArrayList<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            Set<String> patterns = info.getPatternValues();
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            if (patterns.isEmpty()) {
                continue;
            }
            // 每条路径按声明的 HTTP 方法展开。未限制方法的映射保留为一条通配规则。
            for (String p : patterns) {
                if (methods.isEmpty()) {
                    eps.add(new Endpoint("*", p));
                } else {
                    methods.forEach(m -> eps.add(new Endpoint(m.name(), p)));
                }
            }
        }
        return eps;
    }

    /** WebSocket 握手不会注册为 MVC 映射。启动核对和刷新时的未匹配告警都要计入这两类终端。 */
    static List<Endpoint> withPodTerminals(List<Endpoint> mvc) {
        List<Endpoint> all = new ArrayList<>(mvc);
        for (PodTerminalRoute route : PodTerminalRoute.values()) {
            all.add(new Endpoint("GET", route.path()));
        }
        return all;
    }
}

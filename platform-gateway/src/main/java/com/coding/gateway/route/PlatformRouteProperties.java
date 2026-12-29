package com.coding.gateway.route;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.time.Duration;
import java.util.List;

/**
 * 路由表（spec §4、§8.2）。**鉴权与转发共用这一份**：外部路径先解析成 (service, 服务内路径)，
 * 权限表按服务内路径匹配，转发也按它拼上游路径，两边不可能对不上。
 *
 * @param routes                   书写顺序无关，解析按外部前缀最长优先
 * @param permissionReloadInterval 权限表定时重载间隔（权限点管理页改行后，网关最迟这么久生效）
 * @param publicPaths              不需登录、不判权限、也不解析 Bearer 的路径（ant 模式，按 platform-api 的服务内路径匹配；
 *                                 照抄 api 的 spring.security.ignore-urls）
 */
@ConfigurationProperties(prefix = "platform.gateway")
public record PlatformRouteProperties(List<Route> routes, Duration permissionReloadInterval, List<String> publicPaths) {

    /**
     * 将路由和公开路径保存为不可变列表，未配置时分别使用空列表。权限重载间隔默认为 60 秒。
     *
     * @param routes 鉴权和转发共用的路由表
     * @param permissionReloadInterval 定时重新加载权限规则的间隔
     * @param publicPaths 按 API 服务内路径匹配的公开路径模式
     */
    public PlatformRouteProperties {
        routes = routes == null ? List.of() : List.copyOf(routes);
        permissionReloadInterval = permissionReloadInterval == null ? Duration.ofSeconds(60) : permissionReloadInterval;
        publicPaths = publicPaths == null ? List.of() : List.copyOf(publicPaths);
    }

    /**
     * @param service        权限行的 service（platform-api / platform-auth）
     * @param externalPrefix nginx 去掉 /api 之后网关看到的前缀，以 {@code /} 结尾
     * @param internalPrefix 服务内路径前缀（不含 context-path），权限行的 resource 按它写
     * @param uri            上游地址（scheme://host:port）
     * @param contextPath    上游的 servlet context-path（auth 是 /auth，api 为空）
     */
    public record Route(String service, String externalPrefix, String internalPrefix, URI uri, String contextPath) {

        /**
         * 未配置上游上下文路径时使用空字符串，转发时可直接拼接服务内路径。
         *
         * @param service 与权限规则对应的服务标识
         * @param externalPrefix 网关收到的请求路径前缀
         * @param internalPrefix 替换外部前缀后用于权限匹配的服务内前缀
         * @param uri 上游服务地址
         * @param contextPath 转发时追加在服务内路径之前的上游上下文路径
         */
        public Route {
            contextPath = contextPath == null ? "" : contextPath;
        }
    }
}

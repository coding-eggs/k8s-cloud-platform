package com.coding.platformapi.components;

import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.permission.PodTerminalRoute;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.common.components.jwt.AuthorizationView;
import java.util.HashMap;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.TokenUserInfo;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.time.Instant;
import java.util.Map;

/** 在 Pod 终端建立连接前核对用户权限、分配范围与集群状态。 */
@Component
@RequiredArgsConstructor
@Slf4j
public final class PodExecHandshakeInterceptor {
    private final AuthContext auth;
    private final PermissionClosureService permissions;
    private final PlatformTenantNamespaceMapper allocations;
    private final K8sClusterMapper clusters;

    // Only metadata goes into the audit log. Never log the handshake URI or bearer.
    /**
     * 终端连接的目标、调用身份、过期时间和关联分配信息。
     *
     * @param route 终端路由
     * @param user 用户名
     * @param tenant 租户标识
     * @param cluster 集群标识
     * @param namespace 命名空间名称
     * @param pod 目标 Pod 名称
     * @param container 目标容器名称
     * @param action 终端操作
     * @param expires 连接授权过期时间
     * @param allocationId 命名空间分配记录标识
     * @param namespaceUid 命名空间 UID
     */
    record Target(PodTerminalRoute route, String user, String tenant, String cluster,
                  String namespace, String pod, String container, String action, Instant expires,
                  String allocationId, String namespaceUid) {}

    /**
     * 终端握手时核对的用户与租户身份。
     *
     * @param user 用户名
     * @param tenant 租户标识
     */
    record Identity(String user, String tenant) {}

    /** 核对当前用户能否连接到目标 Pod 终端。 */
    boolean allowed(Target target) {
        return allowed(target, new HashMap<>());
    }

    /** 核对当前用户能否连接到目标 Pod 终端。 */
    boolean allowed(Target target, Map<Identity, AuthorizationView> round) {
        // 握手前拒绝已过期或缺少定位信息的目标，避免用不完整身份建立终端连接。
        if (target == null || target.expires() == null || !Instant.now().isBefore(target.expires())
                || !StringUtils.hasText(target.user()) || !StringUtils.hasText(target.namespace())
                || !StringUtils.hasText(target.pod()) || !StringUtils.hasText(target.cluster())
                || !enabled(target.cluster())) {
            return false;
        }
        // 同轮复查按用户名和租户复用权限视图，分配 ID 和空间 UID 仍逐个终端核对。
        AuthorizationView current = round.computeIfAbsent(new Identity(target.user(), target.tenant()),
                id -> permissions.view(id.user(), id.tenant()));
        if (current == null || !current.permissions().contains(target.route().permission())) {
            return false;
        }
        if (target.route() == PodTerminalRoute.CLUSTER) {
            return target.tenant() == null && current.platformRoles().contains("admin");
        }
        if (!StringUtils.hasText(target.tenant()) || !StringUtils.hasText(target.namespaceUid())
                || !StringUtils.hasText(target.allocationId())) {
            return false;
        }
        PlatformTenantNamespace active =
                allocations.selectByTenantClusterNs(target.tenant(), target.cluster(), target.namespace());
        return active != null && target.allocationId().equals(active.getId())
                && target.namespaceUid().equals(active.getNamespaceUid());
    }

    private boolean enabled(String id) {
        K8sCluster cluster = clusters.selectConnectionState(id);
        return cluster != null && Integer.valueOf(1).equals(cluster.getEnabled());
    }

    /** 为指定终端路径创建执行握手授权检查的拦截器。 */
    public HandshakeInterceptor forRoute(PodTerminalRoute route) {
        return new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                           WebSocketHandler handler, Map<String,Object> attrs) {
                Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
                // 非 Servlet 请求或缺少已认证的 JWT 时，直接拒绝握手，不查询租户分配。
                if (!(request instanceof ServletServerHttpRequest servlet) || authentication == null
                        || !authentication.isAuthenticated() || !(authentication.getPrincipal() instanceof Jwt jwt)) {
                    response.setStatusCode(HttpStatus.FORBIDDEN);
                    return false;
                }
                HttpServletRequest r = servlet.getServletRequest();
                TokenUserInfo user = auth.current(authentication);
                String tenant = route == PodTerminalRoute.TENANT ? auth.hatTenantId() : null;
                try {
                    PlatformTenantNamespace allocation = tenant == null ? null : allocations.selectByTenantClusterNs(tenant,
                            r.getParameter("clusterId"), r.getParameter("namespace"));
                    Target target = new Target(route, user == null ? null : user.getUsername(), tenant,
                            r.getParameter("clusterId"), r.getParameter("namespace"), r.getParameter("name"),
                            r.getParameter("container"), r.getParameter("download") == null ? "exec" : "download",
                            jwt.getExpiresAt(), allocation == null ? null : allocation.getId(),
                            allocation == null ? null : allocation.getNamespaceUid());
                    String requested = r.getParameter("tenantId");
                    // 握手拒绝重复参数。请求携带的 tenantId 只用于核对，不能覆盖已解析的租户身份。
                    if (r.getParameterMap().values().stream().allMatch(v -> v.length == 1)
                            && (!StringUtils.hasText(requested) || requested.equals(tenant))
                            && (route != PodTerminalRoute.CLUSTER || user != null
                                && user.getPlatformRoles() != null && user.getPlatformRoles().contains("admin"))
                            && allowed(target)) {
                        attrs.put("terminalTarget", target);
                        attrs.put("terminalBearer", jwt.getTokenValue());
                        return true;
                    }
                } catch (RuntimeException ex) {
                    log.warn("终端授权检查失败 {}", ex.getClass().getSimpleName());
                }
                log.warn("终端握手拒绝 route={}", route);
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }

            @Override public void afterHandshake(ServerHttpRequest req, ServerHttpResponse res,
                                                 WebSocketHandler handler, Exception ex) {}
        };
    }
}

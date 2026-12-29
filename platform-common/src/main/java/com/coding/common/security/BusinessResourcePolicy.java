package com.coding.common.security;

import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Collection;
import java.util.List;

/** 业务资源写入规则。权限来自当前视图的实时授权，不能用请求里的 tenantId 或使用的集群客户端推断。 */
public final class BusinessResourcePolicy {
    private BusinessResourcePolicy() {}

    public static final List<String> RESTRICTED_VOLUMES = List.of("hostPath", "nfs", "csi");
    public static final int NODE_PORT_MIN = 30000;
    public static final int NODE_PORT_MAX = 32767;

    private static boolean platformAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        Collection<? extends GrantedAuthority> authorities = auth.getAuthorities();
        return authorities.stream().anyMatch(a -> PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY.equals(a.getAuthority()))
                && authorities.stream().anyMatch(a -> (PlatformJwtAuthenticationConverter.PLATFORM_AUTHORITY_PREFIX + "admin").equals(a.getAuthority()));
    }

    /**
     * 检查业务工作负载允许使用的卷类型。
     *
     * @param name 目标名称
     */
    public static void checkVolume(Object name, String type) {
        if (type != null && RESTRICTED_VOLUMES.contains(type) && !platformAdmin()) {
            throw denied("volumes[" + name + "]." + type + " 只允许平台管理员在平台视图代管时使用，请移除该挂载或改用 PVC");
        }
    }

    /**
     * 应用允许平台管理员切入租户后使用宿主机目录。独立工作负载继续使用原有卷校验。
     *
     * @param name 卷名
     * @param adminInTenantView 服务端对当前租户身份的平台管理员资格复核结果
     * @throws CloudPlatformException 当前操作者无权挂载宿主机目录
     */
    public static void checkAppHostPath(Object name, boolean adminInTenantView) {
        if (!adminInTenantView && !platformAdmin()) {
            throw denied("volumes[" + name + "].hostPath 只允许平台管理员使用，请移除该挂载或改用 PVC");
        }
    }

    /** 核对服务的对外暴露方式。 */
    public static void checkExposure(String type, List<String> externalIps) {
        boolean lb = "LoadBalancer".equals(type);
        if ((lb || externalIps != null && !externalIps.isEmpty()) && !platformAdmin()) {
            throw denied((lb ? "LoadBalancer" : "externalIPs") + " 只允许平台管理员在平台视图代管时配置，请改用 ClusterIP、NodePort 或平台网关，并移除外部 IP");
        }
    }

    /** 检查业务服务的节点端口限制。 */
    public static void checkNodePort(int port, boolean retained) {
        if (!retained && (port < NODE_PORT_MIN || port > NODE_PORT_MAX)) {
            throw denied("新增或更换的 NodePort 必须在 " + NODE_PORT_MIN + "～" + NODE_PORT_MAX + " 之间，或留空由平台分配");
        }
    }

    private static CloudPlatformException denied(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}

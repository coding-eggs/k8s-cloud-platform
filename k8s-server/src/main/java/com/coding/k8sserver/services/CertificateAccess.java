package com.coding.k8sserver.services;

import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.MountQuery;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Scoped;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.UsageQuery;
import com.coding.data.mapper.auth.*;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.List;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/** 控制器选定访问侧。租户发起的受限操作必须先通过身份、权限、分配及签发策略校验。 */
@Component
public class CertificateAccess {
    /**
     * 证书操作绑定的客户端、集群和命名空间身份。
     *
     * @param client 访问证书资源的客户端
     * @param cluster 集群标识
     * @param ns 命名空间名称
     * @param uid 命名空间 UID
     * @param allocation 命名空间分配记录标识
     * @param tenantId 租户标识
     */
    public record Scope(KubernetesClient client, String cluster, String ns, String uid,
                        String allocation, String tenantId) {
        /** 以当前范围是否带有租户标识判断是否属于租户范围。 */
        public boolean tenant() { return tenantId != null; }
    }

    private final KubernetesClientFactory clients;
    private final ResourceAccessResolver access;
    private final PlatformTenantNamespaceMapper allocations;
    private final PermissionClosureService permissions;

    /**
     * 将集群和命名空间的访问范围与当前用户权限一起校验。证书管理和挂载凭据查询分别核对所需权限。
     *
     * @param clients 提供目标集群的管理端和租户客户端
     * @param access 解析命名空间访问身份并检查集群访问权
     * @param allocations 核对目标命名空间的分配记录
     * @param users 按登录身份查询用户
     * @param roles 查询用户的平台角色
     * @param tenantRoles 查询用户在目标租户的角色
     * @param rights 解析角色对应的权限
     */
    public CertificateAccess(KubernetesClientFactory clients, ResourceAccessResolver access,
                             PlatformTenantNamespaceMapper allocations, PlatformUserMapper users,
                             PlatformUserRoleMapper roles, PlatformUserTenantRoleMapper tenantRoles,
                             PlatformPermissionMapper rights) {
        this.clients = clients;
        this.access = access;
        this.allocations = allocations;
        this.permissions = new PermissionClosureService(users, roles, tenantRoles, rights);
    }

    /** 挂载沿用 Secret 列表权限，工作负载编辑者不需要证书签发权限。 */
    public Scope mounts(MountQuery request) {
        CertificateRules.namespace(request.namespace());
        // 先核实命名空间访问范围，再按当前视图确定查询权限时使用的租户。
        ResourceAccessResolver.AccessContext ctx =
                access.resolveNamespacedAccess(request.tenantId(), request.clusterId(), request.namespace());
        String tenantId = ctx.adminMode() ? null : ctx.tenantId();
        if (!ctx.adminMode() && tenantId == null) {
            throw forbidden();
        }
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        // 挂载候选只检查 Secret 列表权限，无需取得证书管理权限。
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)
                || !permissions.permissions(username(jwt), tenantId).contains("tenant:secret:list")) {
            throw forbidden();
        }
        // 权限通过后还要核对实际命名空间和分配，防止读取同名重建空间的凭据。
        return target(request.clusterId(), request.namespace(), tenantId);
    }

    /** 集群端的 Secret 与工作负载读操作仍使用原租户的 SA。 */
    public KubernetesClient reader(Scope scope) {
        return scope.tenant() ? clients.getTenantClient(scope.cluster(), scope.tenantId()) : scope.client();
    }

    /** 确定证书操作所使用的访问范围和身份。 */
    public Scope resolve(Scoped request, boolean tenant, boolean write) {
        if (request.clusterId() == null || request.clusterId().isBlank()) {
            throw invalid("请选择集群");
        }
        CertificateRules.namespace(request.namespace());
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)) {
            throw forbidden();
        }
        String cluster = request.clusterId(), ns = request.namespace();
        String tenantId = null;
        if (tenant) {
            // 租户入口只接受已绑定租户的上下文，平台代管模式不能作为租户继续访问。
            ResourceAccessResolver.AccessContext ctx = access.resolveNamespacedAccess(null, cluster, ns);
            if (ctx.adminMode() || ctx.tenantId() == null) {
                throw forbidden();
            }
            tenantId = ctx.tenantId();
        } else {
            access.assertClusterAccess(cluster);
            if (auth.getAuthorities().stream().noneMatch(a ->
                    (PlatformJwtAuthenticationConverter.PLATFORM_AUTHORITY_PREFIX + "admin").equals(a.getAuthority()))) {
                throw forbidden();
            }
        }
        String code = tenant ? "tenant:certificate:" + (write ? "manage" : "read") : "platform:cluster:manage";
        // 按令牌身份和当前租户重新查询权限，区分租户读写与平台集群管理。
        List<String> rights = permissions.permissions(username(jwt), tenantId);
        if (!rights.contains(code)) {
            throw forbidden();
        }
        // 租户查询证书使用情况还需同时具备工作负载和 Pod 列表权限。
        if (tenant && request instanceof UsageQuery &&
                !(rights.contains("tenant:workload:list") && rights.contains("tenant:pod:list"))) {
            throw forbidden();
        }
        return target(cluster, ns, tenantId);
    }

    private static String username(Jwt jwt) {
        Map<String, Object> data = jwt.getClaimAsMap("data");
        return data != null && data.get("username") instanceof String u ? u : jwt.getSubject();
    }

    Scope target(String cluster, String ns, String tenantId) {
        // 仅采用唯一、有效且未过期的分配，租户操作还要匹配租户和分配 ID。
        List<PlatformTenantNamespace> rows = allocations.selectByClusterAndNs(cluster, ns);
        PlatformTenantNamespace row = rows.size() == 1 ? rows.getFirst() : null;
        if (row != null && (!"ACTIVE".equals(row.getLifecycle()) ||
                row.getExpiresAt() != null && row.getExpiresAt() <= System.currentTimeMillis())) {
            row = null;
        }
        if (tenantId != null && (row == null || !tenantId.equals(row.getTenantId()) || row.getId() == null)) {
            throw forbidden();
        }
        KubernetesClient client = clients.getAdminClient(cluster);
        // 管理端读取实际命名空间的 UID，已有分配记录提供 UID 时必须与之相符。
        Namespace current = client.namespaces().withName(ns).get();
        if (current == null || current.getMetadata().getUid() == null || current.getMetadata().getDeletionTimestamp() != null) {
            throw invalid("命名空间不存在或正在删除");
        }
        String uid = current.getMetadata().getUid();
        if (row != null && row.getNamespaceUid() != null && !uid.equals(row.getNamespaceUid())) {
            throw invalid("命名空间已重建，请先核对租户分配");
        }
        return new Scope(client, cluster, ns, uid, row == null ? null : row.getId(), tenantId);
    }

    private static CloudPlatformException forbidden() {
        return new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
    }
}

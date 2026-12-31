package com.coding.k8sserver.components;

import com.coding.common.security.NamespaceOwnership;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Namespace;
import com.coding.common.audit.AuditTrail;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.data.models.system.UserTenantInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** 租户视图始终校验有效分配并使用租户 SA。平台视图按当前授权选择管理客户端。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResourceAccessResolver {

    private final PlatformTenantMapper platformTenantMapper;

    private final K8sClusterMapper k8sClusterMapper;

    private final JsonMapper jsonMapper;
    private final PlatformTenantNamespaceMapper allocations;
    private final KubernetesClientFactory clients;

    /**
     * 解析结果：生效租户 + 是否 admin 模式（决定 client 选择）
     *
     * @param tenantId 租户标识
     * @param adminMode 是否使用管理员模式
     */
    public record AccessContext(String tenantId, boolean adminMode) {
    }

    /** 判断当前请求是否处于平台视图。切入租户后即使有受限资源权限，也仍使用租户身份。 */
    public boolean isPlatformSide() {
        return isPlatformSide(SecurityContextHolder.getContext().getAuthentication());
    }

    /**
     * 命名空间域访问解析（REST）：身份取自当前 SecurityContext + 分配表边界校验，返回生效上下文
     */
    public AccessContext resolveNamespacedAccess(String explicitTenantId, String clusterId, String namespace) {
        return resolveNamespacedAccess(SecurityContextHolder.getContext().getAuthentication(),
                explicitTenantId, clusterId, namespace);
    }

    /**
     * 命名空间域访问解析（显式身份）：WS 握手跑在 Tomcat worker 线程、thread-local SecurityContext 为空，
     * 由 {@code HandshakeInterceptor} 在握手期捕获的 Authentication 显式传入。逻辑与 REST 版完全一致。
     */
    public AccessContext resolveNamespacedAccess(Authentication auth, String explicitTenantId, String clusterId, String namespace) {
        String tokenTenantId = tokenTenantIdFrom(auth);

        // 只有令牌未绑定租户的平台身份才走平台路径，已选择租户的请求仍受租户范围约束。
        if (tokenTenantId == null && isPlatformSide(auth)) {
            assertClusterAccess(clusterId);
            if (!StringUtils.hasText(namespace)) {
                throw NamespaceOwnership.mismatch();
            }
            // 已分配空间须核对租户和线上 UID，未分配空间仅允许未显式指定租户的请求。
            PlatformTenantNamespace owner = NamespaceOwnership.verify(allocations.selectByClusterAndNs(clusterId, namespace),
                    explicitTenantId, () -> AuditTrail.verifying(() -> {
                        Namespace live = clients.getAdminClient(clusterId).namespaces().withName(namespace).get();
                        return live == null || live.getMetadata().getDeletionTimestamp() != null
                                ? null : live.getMetadata().getUid();
                    }));
            String tenantId = owner == null ? null : owner.getTenantId();
            AuditTrail.target(tenantId, clusterId, namespace);
            return new AccessContext(tenantId, true);
        }

        // 租户路径以令牌为准，请求中显式指定的租户只能与其一致。
        if (tokenTenantId == null) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
        }
        if (StringUtils.hasText(explicitTenantId) && !tokenTenantId.equals(explicitTenantId)) {
            log.warn("Tenant mismatch: token={}, request={}", tokenTenantId, explicitTenantId);
            throw new CloudPlatformException(EnumResponseType.TENANT_MISMATCH);
        }
        // 租户访问按令牌中的租户、目标集群和命名空间核对分配关系。
        assertNamespacedAccess(tokenTenantId, clusterId, namespace);
        AuditTrail.target(tokenTenantId, clusterId, namespace);
        return new AccessContext(tokenTenantId, false);
    }

    /**命名空间边界：(tenantId, clusterId, namespace) 三元组必须在分配表中存在 */
    public void assertNamespacedAccess(String tenantId, String clusterId, String namespace) {
        if (!StringUtils.hasText(tenantId) || !StringUtils.hasText(clusterId) || !StringUtils.hasText(namespace)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少租户/集群/命名空间参数");
        }
        if (!platformTenantMapper.hasNamespaceAccess(tenantId, clusterId, namespace)) {
            log.warn("Blocked: tenant {} has no allocation for ns {} in cluster {}", tenantId, namespace, clusterId);
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE);
        }
    }

    /**
     * 只问不做：这个租户对这个命名空间有没有分配行。
     *
     * <p>供「候选类」端点判可读 —— 不可读时返回空列表，不该抛错（候选是便利，不是保存的前提）。
     * 与 {@link #assertNamespacedAccess} 走的是**同一条查询**：判定只能有一处，否则两跳迟早漂移。
     */
    public boolean mayAccessNamespace(String tenantId, String clusterId, String namespace) {
        return StringUtils.hasText(tenantId) && StringUtils.hasText(clusterId) && StringUtils.hasText(namespace)
                && platformTenantMapper.hasNamespaceAccess(tenantId, clusterId, namespace);
    }

    /** 平台视图可代管，租户视图必须与服务端确认的目标租户一致。 */
    public void assertTenantOrPlatform(String tenantId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String current = tokenTenantIdFrom(auth);
        if (!StringUtils.hasText(current)) {
            assertPlatformSide(auth);
        } else if (!current.equals(tenantId)) {
            throw new CloudPlatformException(EnumResponseType.TENANT_MISMATCH);
        }
    }

    /**
     * 核对当前访问是否具备集群管理权限。
     *
     * @param clusterId 目标集群标识
     */
    public void assertClusterAdmin(String clusterId) {
        assertClusterAdmin(SecurityContextHolder.getContext().getAuthentication(), clusterId);
    }

    /**
     * 核对并限定租户可访问的资源范围。
     *
     * @param auth 用于提取令牌租户的当前认证信息
     * @param requested 请求指定的租户标识，非空白时必须与令牌租户一致
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 通过命名空间访问校验的令牌租户标识
     */
    public String requireTenantScope(Authentication auth, String requested, String clusterId, String namespace) {
        String tenant = tokenTenantIdFrom(auth);
        if (!StringUtils.hasText(tenant) || (StringUtils.hasText(requested) && !tenant.equals(requested))) {
            throw new CloudPlatformException(EnumResponseType.TENANT_MISMATCH);
        }
        assertNamespacedAccess(tenant, clusterId, namespace);
        return tenant;
    }

    /**
     * 核对当前访问是否具备集群管理权限。
     *
     * @param auth 用于校验平台身份及管理员权限的当前认证信息
     * @param clusterId 目标集群标识
     */
    public void assertClusterAdmin(Authentication auth, String clusterId) {
        assertClusterAccess(clusterId);
        assertPlatformSide(auth);
        if (auth.getAuthorities().stream().noneMatch(a ->
                (PlatformJwtAuthenticationConverter.PLATFORM_AUTHORITY_PREFIX + "admin").equals(a.getAuthority()))) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
        }
    }

    /**集群域边界：clusterId 必须是平台已登记的集群 */
    public void assertClusterAccess(String clusterId) {
        if (!StringUtils.hasText(clusterId) || k8sClusterMapper.selectByPrimaryKey(clusterId) == null) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        }
    }

    /** 选中租户时使用租户 SA，平台视图才允许通过平台入口代管。 */
    public AccessContext resolveNamespacedAccessOrPlatform(String explicitTenantId, String clusterId,
                                                           String namespace) {
        return resolveNamespacedAccess(explicitTenantId, clusterId, namespace);
    }

    /** 核对平台身份与集群登记。单空间入口还会继续核对目标空间，跨空间列表直接使用此上下文。 */
    public AccessContext resolvePlatformNamespacedAccess(String clusterId) {
        assertPlatformSide(SecurityContextHolder.getContext().getAuthentication());
        assertClusterAccess(clusterId);
        return new AccessContext(null, true);
    }

    /** 只有当前平台视图可以请求管理员客户端。 */
    private void assertPlatformSide(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) {
            throw new CloudPlatformException(EnumResponseType.USER_UN_LOGIN);
        }
        if (!isPlatformSide(auth)) {
            log.warn("Blocked: user={} 没有当前平台视图授权，不得进入 admin 代操作模式",
                    auth.getName());
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
        }
    }

    /** 实时平台授权仅在未选择租户时生效。 */
    private boolean isPlatformSide(Authentication auth) {
        return auth != null && auth.isAuthenticated() && auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY::equals)
                && tokenTenantIdFrom(auth) == null;
    }

    /**从给定 Authentication 的 JWT data claim 提取租户身份；admin token / 无 claim → null（走 admin 模式）。
     * auth 为 null（如 WS worker 线程未捕获到握手身份）→ USER_UN_LOGIN，而非 NPE。 */
    private String tokenTenantIdFrom(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof Jwt jwt)) {
            throw new CloudPlatformException(EnumResponseType.USER_UN_LOGIN);
        }
        try {
            TokenUserInfo userInfo = jsonMapper.convertValue(jwt.getClaim("data"), new TypeReference<>() {});
            UserTenantInfo tenantInfo = userInfo != null ? userInfo.getTenantInfo() : null;
            if (tenantInfo == null) {
                return null;
            }
            if (StringUtils.hasText(tenantInfo.getTenantId())) {
                return tenantInfo.getTenantId();
            }
        } catch (Exception e) {
            log.warn("租户身份解析失败，拒绝请求");
        }
        throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
    }
}

package com.coding.platformapi.services;

import com.coding.common.components.jwt.PermissionAuthorityNames;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.k8s.K8sComponentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Set;

/** 在管理面核验证书操作范围，并转交执行面处理证书及签发配置。 */
@Service
@RequiredArgsConstructor
public class CertificateService {
    private final K8sComponentClient client;
    private final AuthContext auth;
    private final NamespaceAccessGuard namespaces;
    private final ComponentFeatureGuard guard;

    /** 查询证书及签发配置。 */
    public View read(boolean platform, Query body) {
        checkAccess(platform, false, body);
        return client.certificates(platform, body);
    }

    /** 查询证书的使用情况。 */
    public List<Usage> usages(boolean platform, UsageQuery body) {
        Set<String> granted = checkAccess(platform, false, body);
        // 租户查看证书引用时，除了证书读取权限，还必须同时具备工作负载和 Pod 的列表权限。
        if (!platform && (!granted.contains(PermissionAuthorityNames.perm("tenant:workload:list"))
                || !granted.contains(PermissionAuthorityNames.perm("tenant:pod:list")))) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT, "查看证书引用需要工作负载和 Pod 列表权限");
        }
        return client.certificateUsages(platform, body);
    }

    /** 列出可供挂载的证书。 */
    public List<Mountable> mountOptions(MountQuery body) {
        if (!authorities().contains(PermissionAuthorityNames.perm("tenant:secret:list"))) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT, "缺少 Secret 列表权限");
        }
        if (!auth.isPlatformSide()) {
            String tenantId = auth.hatTenantId();
            if (!StringUtils.hasText(tenantId)) {
                throw new CloudPlatformException(EnumResponseType.TOKEN_TENANT_MISSING);
            }
            if (StringUtils.hasText(body.tenantId()) && !tenantId.equals(body.tenantId())) {
                throw new CloudPlatformException(EnumResponseType.TENANT_MISMATCH);
            }
        }
        checkNamespace(body);
        // 请求中的租户 ID 可以省略。校验后通过 effectiveTenantId 解析下游查询使用的租户 ID。
        return client.certificateMountOptions(new MountQuery(body.clusterId(), body.namespace(),
                auth.effectiveTenantId(body.tenantId())));
    }

    /** 签发证书。 */
    public Status issue(boolean platform, Issue body) {
        checkAccess(platform, true, body);
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "申请证书");
        return client.issueCertificate(platform, body);
    }

    /** 更新证书配置。 */
    public Status update(boolean platform, Issue body) {
        checkAccess(platform, true, body);
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "修改证书");
        return client.updateCertificate(platform, body);
    }

    /** 触发证书续期。 */
    public Status renew(boolean platform, Action body) {
        checkAccess(platform, true, body);
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "续期证书");
        return client.renewCertificate(platform, body);
    }

    /** 删除证书。 */
    public void delete(boolean platform, Action body) {
        checkAccess(platform, true, body);
        client.deleteCertificate(platform, body);
    }

    /** 创建证书签发方。 */
    public Issuer createIssuer(IssuerSetup body) {
        checkAccess(true, true, body);
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "创建签发者");
        return client.createCertificateIssuer(body);
    }

    /** 更新证书授权策略。 */
    public void setPolicy(Policy body) {
        checkAccess(true, true, body);
        if (body.enabled()) {
            guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "启用证书签发策略");
        }
        client.setCertificatePolicy(body);
    }

    private static Set<String> authorities() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new CloudPlatformException(EnumResponseType.USER_UN_LOGIN);
        }
        return AuthorityUtils.authorityListToSet(authentication.getAuthorities());
    }

    private Set<String> checkAccess(boolean platform, boolean write, Scoped body) {
        Set<String> authorities = authorities();
        if (platform) {
            if (!authorities.contains(PermissionAuthorityNames.platform("admin"))
                    || !authorities.contains(PermissionAuthorityNames.perm("platform:cluster:manage"))) {
                throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT, "仅具有集群管理权限的平台管理员可管理集群证书");
            }
        } else {
            // 平台身份即使携带租户信息也会使用 admin client，不能从租户入口代签。
            String permission = write ? "tenant:certificate:manage" : "tenant:certificate:read";
            if (auth.isPlatformSide() || !StringUtils.hasText(auth.hatTenantId())
                    || !authorities.contains(PermissionAuthorityNames.perm(permission))) {
                throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT, "缺少租户身份或证书权限");
            }
        }
        checkNamespace(body);
        return authorities;
    }

    private void checkNamespace(Scoped body) {
        if (!StringUtils.hasText(body.clusterId()) || !StringUtils.hasText(body.namespace())) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, "请选择集群和命名空间");
        }
        namespaces.assertAccessible(body.clusterId(), body.namespace());
    }
}

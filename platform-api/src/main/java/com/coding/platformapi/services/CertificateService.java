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
        // 先按平台或租户入口核对读取权限，再校验集群和命名空间范围。
        checkAccess(platform, false, body);
        return client.certificates(platform, body);
    }

    /** 查询证书的使用情况。 */
    public List<Usage> usages(boolean platform, UsageQuery body) {
        // 取回本次证书读取校验使用的权限集合，继续检查查询引用所需的权限。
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
        // 即使具备 Secret 列表权限，挂载候选仍限于可访问的命名空间。
        checkNamespace(body);
        // 请求中的租户 ID 可以省略。校验后通过 effectiveTenantId 解析下游查询使用的租户 ID。
        return client.certificateMountOptions(new MountQuery(body.clusterId(), body.namespace(),
                auth.effectiveTenantId(body.tenantId())));
    }

    /** 签发证书。 */
    public Status issue(boolean platform, Issue body) {
        // 签发前按入口分别校验平台集群管理权限或租户证书管理权限，并核对命名空间。
        checkAccess(platform, true, body);
        // 确认目标集群的证书能力可用后才允许申请。
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "申请证书");
        // 沿用通过权限校验的入口类型，交给对应的执行面接口签发。
        return client.issueCertificate(platform, body);
    }

    /** 更新证书配置。 */
    public Status update(boolean platform, Issue body) {
        // 修改已有证书也要按当前身份重新校验证书写权限和命名空间。
        checkAccess(platform, true, body);
        // 确认目标集群仍可处理证书配置变更。
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "修改证书");
        // 使用与权限检查一致的证书范围提交修改。
        return client.updateCertificate(platform, body);
    }

    /** 触发证书续期。 */
    public Status renew(boolean platform, Action body) {
        // 续期属于写操作，按证书所属入口检查管理权限和空间范围。
        checkAccess(platform, true, body);
        // 触发续期前确认目标集群的证书能力可用。
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "续期证书");
        // 将续期动作发往已核验的平台或租户证书入口。
        return client.renewCertificate(platform, body);
    }

    /** 删除证书。 */
    public void delete(boolean platform, Action body) {
        // 删除仍要求对应范围的写权限和命名空间访问权。
        checkAccess(platform, true, body);
        // 清理已有证书不额外要求签发组件处于可用状态。
        client.deleteCertificate(platform, body);
    }

    /** 创建证书签发方。 */
    public Issuer createIssuer(IssuerSetup body) {
        // 创建签发者限定在平台管理入口，必须同时具备管理员角色和集群管理权限。
        checkAccess(true, true, body);
        // 在创建签发者前检查集群是否提供证书能力。
        guard.require(body.clusterId(), ComponentFeatureGuard.CERTIFICATES, "创建签发者");
        // 通过平台证书接口提交签发者配置，不走租户签发路径。
        return client.createCertificateIssuer(body);
    }

    /** 更新证书授权策略。 */
    public void setPolicy(Policy body) {
        // 修改签发策略始终需要平台管理权限，只有启用时才检查签发能力。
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
        // 身份和权限校验通过后，平台与租户入口都要检查请求的目标空间。
        checkNamespace(body);
        return authorities;
    }

    private void checkNamespace(Scoped body) {
        if (!StringUtils.hasText(body.clusterId()) || !StringUtils.hasText(body.namespace())) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, "请选择集群和命名空间");
        }
        // 目标字段齐全后再按集群和命名空间核对访问范围。
        namespaces.assertAccessible(body.clusterId(), body.namespace());
    }
}

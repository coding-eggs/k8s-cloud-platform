package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.admin.AdminCleanupRequest;
import com.coding.common.utils.K8sNaming;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.TenantCreateRequest;
import com.coding.platformapi.models.TenantKeyRequest;
import com.coding.platformapi.models.TenantUpdateRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 租户管理：创建时按全量矩阵在各启用集群创建 SA（tn-<service_account>）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantService {

    private final PlatformTenantMapper tenantMapper;
    private final PlatformTenantNamespaceMapper allocationMapper;
    private final K8sProvisioningService provisioning;
    private final K8sLifecycleClient adminClient;
    private final TenantMemberService memberSvc;
    private final HarborRegistryService harborRegistry;
    /** 租户启用后把拉取凭据补铺到它各集群的命名空间（spec 2026-10-31 §6.6） */
    private final RegistryPullSecretService pullSecrets;
    private final TransactionTemplate transaction;
    private final AuthorizationInvalidation invalidation;

    /** 创建租户。 */
    public PlatformTenant create(TenantCreateRequest req) {
        if (!StringUtils.hasText(req.getName())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "租户名称不能为空");
        }
        K8sNaming.validateRawName(req.getServiceAccount(), K8sNaming.TENANT_SA_PREFIX, "serviceAccount");

        if (tenantMapper.selectByServiceAccount(req.getServiceAccount()) != null) {
            throw new CloudPlatformException(EnumResponseType.SERVICE_ACCOUNT_NAME_EXIST);
        }

        Date now = new Date();
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId(ULIDGenerator.generateULID());
        tenant.setName(req.getName());
        tenant.setServiceAccount(req.getServiceAccount());
        tenant.setStatus(req.getStatus() != null ? req.getStatus().byteValue() : (byte) 1);
        tenant.setCreatedAt(now);
        tenant.setUpdatedAt(now);
        // 先原子提交租户和可选负责人的全部授权，再配置外部集群及镜像仓库。
        transaction.executeWithoutResult(status -> {
            tenantMapper.insert(tenant);
            if (StringUtils.hasText(req.getOwnerUserId())) {
                memberSvc.assignInitialOwner(tenant.getId(), req.getOwnerUserId());
            }
        });

        if (tenant.getStatus() == 1) {
            provisionTenantSas(tenant.getId());
        }
        // Harbor 项目/凭据：best-effort，失败不阻塞建租户（可在集群组件面板手动同步）。
        // 停用状态建的租户不同步 —— 凭据会被同步流程跳过。
        if (tenant.getStatus() == 1) {
            try {
                harborRegistry.ensureForTenantOnInstalledClusters(tenant.getId());
            } catch (Exception e) {
                log.warn("租户 {} 的 Harbor 项目同步失败（不阻塞创建）", tenant.getId(), FailureDiagnostics.diagnostic(e));
            }
        }
        return tenant;
    }

    /** 租户列表。 */
    public List<PlatformTenant> list() {
        return tenantMapper.listAll();
    }

    /** 租户详情。 */
    public PlatformTenant get(TenantKeyRequest req) {
        return require(req.getId());
    }

    /** 更新租户。 */
    public PlatformTenant update(TenantUpdateRequest req) {
        PlatformTenant existing = require(req.getId());
        PlatformTenant upd = new PlatformTenant();
        upd.setId(req.getId());
        upd.setName(req.getName());
        if (req.getStatus() != null) {
            if (req.getStatus() != 0 && req.getStatus() != 1) {
                throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "status 只能为 0 或 1");
            }
            upd.setStatus(req.getStatus().byteValue());
        }
        upd.setUpdatedAt(new Date());
        tenantMapper.updateByPrimaryKeySelective(upd);
        if (upd.getStatus() != null || upd.getDeletedAt() != null) {
            invalidation.tenant(upd.getId());
        }

        // 停用/启用租户 → Harbor 凭据开关跟随（停用后流水线选不到）
        if (req.getStatus() != null) {
            try {
                harborRegistry.onTenantStatusChanged(req.getId());
            } catch (Exception e) {
                log.warn("租户 {} 的 Harbor 凭据状态同步失败", req.getId(), FailureDiagnostics.diagnostic(e));
            }
        }

        // 重新启用 → 补建各集群 SA（幂等）+ 补建 Harbor 项目/凭据（停用期间建的租户没有行）
        if (req.getStatus() != null && req.getStatus() == 1 && existing.getStatus() != null && existing.getStatus() != 1) {
            provisionTenantSas(req.getId());
            try {
                harborRegistry.ensureForTenantOnInstalledClusters(req.getId());
            } catch (Exception e) {
                log.warn("租户 {} 启用后 Harbor 项目同步失败", req.getId(), FailureDiagnostics.diagnostic(e));
            }
            // 停用期间建的 Harbor 项目 / 凭据没有任何东西去铺设命名空间 —— 这里补一次
            try {
                pullSecrets.resyncTenantEverywhere(req.getId());
            } catch (Exception e) {
                log.warn("租户 {} 启用后拉取凭据下发失败", req.getId(), FailureDiagnostics.diagnostic(e));
            }
        }
        return tenantMapper.selectByPrimaryKey(req.getId());
    }

    /** 删除租户。 */
    public void delete(TenantKeyRequest req) {
        // 在同一事务内锁定租户、检查剩余空间分配并标记删除。集群和 Harbor 清理在事务回调结束后执行。
        PlatformTenant tenant = transaction.execute(tx -> {
            if (tenantMapper.lockExisting(req.getId()) == null) {
                throw new CloudPlatformException(EnumResponseType.TENANT_NOT_EXIST);
            }
            PlatformTenant current = require(req.getId());
            List<PlatformTenantNamespace> spaces = allocationMapper.listByTenant(current.getId());
            if (!spaces.isEmpty()) {
                String names = spaces.stream().map(r -> r.getClusterId() + "/" + r.getNamespace())
                        .collect(Collectors.joining("、"));
                throw new CloudPlatformException(EnumResponseType.TENANT_HAS_NAMESPACE_ALLOCATIONS,
                        "请先完成命名空间回收：" + names);
            }
            Date now = new Date();
            PlatformTenant upd = new PlatformTenant();
            upd.setId(current.getId());
            upd.setDeletedAt(now);
            upd.setUpdatedAt(now);
            tenantMapper.updateByPrimaryKeySelective(upd);
            return current;
        });
        invalidation.tenant(tenant.getId());
        Set<String> saClusterIds = new HashSet<>();
        provisioning.enabledClusters().forEach(c -> saClusterIds.add(c.getClusterId()));
        AdminCleanupRequest cleanup = new AdminCleanupRequest();
        cleanup.setTenantId(tenant.getId());
        cleanup.setServiceAccount(tenant.getServiceAccount());
        cleanup.setSaClusterIds(List.copyOf(saClusterIds));
        adminClient.cleanupTenant(cleanup);
        try {
            harborRegistry.onTenantDeleted(tenant.getId());
        } catch (Exception e) {
            log.warn("租户 {} 的 Harbor 项目/凭据回收失败", tenant.getId(), FailureDiagnostics.diagnostic(e));
        }
        log.info("租户 {} 已删除并清理 K8s 侧对象", tenant.getId());
    }

    /**
     * 重新执行租户 SA 开通（幂等）：创建失败重试 / 集群重建后恢复
     */
    public PlatformTenant provision(TenantKeyRequest req) {
        PlatformTenant tenant = require(req.getId());
        if (tenant.getStatus() == null || tenant.getStatus() != 1) {
            throw new CloudPlatformException(EnumResponseType.TENANT_DISABLED);
        }
        provisionTenantSas(tenant.getId());
        return tenant;
    }

    private void provisionTenantSas(String tenantId) {
        PlatformTenant tenant = tenantMapper.selectByPrimaryKey(tenantId);
        for (K8sCluster cluster : provisioning.enabledClusters()) {
            try {
                adminClient.ensureTenantSa(cluster.getClusterId(), tenant.getServiceAccount());
            } catch (Exception e) {
                log.warn("集群 {} 创建租户 SA 失败", cluster.getClusterId(), FailureDiagnostics.diagnostic(e));
            }
        }
    }

    private PlatformTenant require(String id) {
        PlatformTenant tenant = tenantMapper.selectByPrimaryKey(id);
        if (tenant == null) {
            throw new CloudPlatformException(EnumResponseType.TENANT_NOT_EXIST);
        }
        return tenant;
    }
}

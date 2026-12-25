package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.function.Consumer;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.utils.K8sNaming;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.AllocationCreateRequest;
import com.coding.platformapi.models.AllocationQueryRequest;
import java.util.ArrayList;
import java.util.Objects;
import java.util.Set;
import com.coding.common.security.AuthContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 命名空间分配：DB 先行（/rolebindings 的分配表边界前提），随后 K8s 侧四步
 * （ensure ns → sync 模板 ClusterRole → ensure SA → 建 RoleBinding，全部经 k8s-server 通用端点），
 * 授权完成前分配不可用。中途失败保留分配记录，重试只面向原目标。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NamespaceAllocationService {

    private final PlatformTenantMapper tenantMapper;
    private final PlatformTenantNamespaceMapper allocationMapper;
    private final K8sClusterMapper clusterMapper;
    private final PlatformRbacTemplateMapper templateMapper;
    private final K8sProvisioningService provisioning;
    private final K8sLifecycleClient adminClient;
    private final NamespaceService namespaceService;
    private final AuthContext authContext;

    /** 分配完就把拉取凭据铺好 —— 租户拿到这个 ns 的第一刻起就该能拉自己的镜像（spec §6.6） */
    private final RegistryPullSecretService pullSecrets;
    private final PlatformTransactionManager transactions;

    /** 「这个命名空间已经归谁了」—— 冲突文案要指名道姓，否则管理员只能去库里翻 */
    private String describeHolder(PlatformTenantNamespace row) {
        String tenantId = row.getTenantId();
        PlatformTenant t = tenantId == null ? null : tenantMapper.selectByPrimaryKey(tenantId);
        String name = t != null && t.getName() != null ? t.getName() : tenantId;
        return "租户「" + name + "」—— 一个命名空间只能归属一个租户，请先完成原空间回收";
    }

    /**
     * 接管已有命名空间时核对的 UID 和资源情况。
     *
     * @param uid 被接管命名空间的 UID
     * @param pods Pod 数量
     * @param workloads 工作负载清单
     * @param volumes 存储卷清单
     * @param endpoints 端点清单
     * @param conflicts 接管冲突项
     */
    @Schema(description = "接管已有命名空间时的身份、资源与冲突检查结果")
    public record Adoption(
            @Schema(description = "被接管命名空间的 UID") String uid,
            @Schema(description = "Pod 数量") int pods,
            @Schema(description = "工作负载清单") List<String> workloads,
            @Schema(description = "存储卷清单") List<String> volumes,
            @Schema(description = "端点清单") List<String> endpoints,
            @Schema(description = "接管冲突项") List<String> conflicts) {}

    /** 预览命名空间分配信息。 */
    public Adoption preview(AllocationCreateRequest req) {
        if (authContext.hatTenantId() != null) {
            throw new CloudPlatformException(
                    EnumResponseType.NON_AUTH_ENTRY_POINT, "请切换到平台视图后再分配命名空间");
        }
        PlatformTenant tenant = requireEnabledTenant(req.getTenantId());
        requireEnabledCluster(req.getClusterId());
        K8sNaming.validateRawName(req.getNamespace(), "", "namespace");
        if (!allocationMapper.selectByClusterAndNs(req.getClusterId(),req.getNamespace()).isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_ALREADY_ALLOCATED, "该命名空间已有分配或正在回收");
        }
        PlatformTenantNamespace scope = new PlatformTenantNamespace();
        scope.setClusterId(req.getClusterId());
        scope.setNamespace(req.getNamespace());
        ArrayList<String> conflicts = new ArrayList<>(allocationMapper.adoptionConflicts(scope));
        if (invalidSystemAssignment(req, tenant)) {
            conflicts.add("系统空间仅允许由平台默认租户（tn-default）长期代管");
        }
        String uid = adminClient.namespaceUid(req.getClusterId(),req.getNamespace());
        if (uid == null) {
            return new Adoption(null,0,List.of(),List.of(),List.of(),conflicts);
        }
        NamespaceRecoveryPreview info = adminClient.recoveryPreview(req.getClusterId(),req.getNamespace());
        if (!uid.equals(info.uid())) {
            throw allocationValidation("命名空间已发生变化，请重新预览并确认分配");
        }
        conflicts.addAll(info.ownershipWarnings());
        return new Adoption(uid,info.pods(),info.workloads(),info.volumes(),info.endpoints(),conflicts);
    }

    private static CloudPlatformException allocationValidation(String message) {
        return new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, message);
    }

    private boolean invalidSystemAssignment(AllocationCreateRequest req, PlatformTenant tenant) {
        // 租户展示名称可以修改，SA 名在租户创建后固定且唯一。
        return namespaceService.protectedNamespace(req.getNamespace())
                && (!"default".equals(tenant.getServiceAccount()) || req.getExpiresAt() != null);
    }

    /** 重试命名空间分配。 */
    public PlatformTenantNamespace retry(String id) {
        if (authContext.hatTenantId() != null) {
            throw new IllegalArgumentException("请在平台视图操作");
        }
        PlatformTenantNamespace row = allocationMapper.selectByPrimaryKey(id);
        if (row == null || allocationMapper.fromRequest(id) != 0) {
            throw new IllegalArgumentException("原分配不存在或需在空间申请中重试");
        }
        AllocationCreateRequest req = new AllocationCreateRequest();
        req.setTenantId(row.getTenantId());
        req.setClusterId(row.getClusterId());
        req.setNamespace(row.getNamespace());
        req.setRoleTemplateId(row.getRoleTemplateId());
        req.setExpiresAt(row.getExpiresAt());
        return allocate(req,id,false,row.getNamespaceUid(),null);
    }

    /** 创建命名空间分配。 */
    public PlatformTenantNamespace create(AllocationCreateRequest req) {
        return allocate(req, null, false, null, null);
    }

    /**
     * 按申请记录创建命名空间分配。
     *
     * @param allocationId 命名空间分配记录标识
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PlatformTenantNamespace createForRequest(AllocationCreateRequest req, String allocationId) {
        return allocate(req, allocationId, true, null, null);
    }

    /**
     * 创建带 GPU 配额的命名空间分配。
     *
     * @param allocationId 命名空间分配记录标识
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PlatformTenantNamespace createWithGpuQuota(AllocationCreateRequest req, String allocationId, String namespaceUid,
                                                      Consumer<String> configureQuota) {
        return allocate(req,allocationId,true,namespaceUid,configureQuota);
    }

    /**
     * 依据分配记录推进命名空间创建、授权及配额写入，重试时核对当前执行身份。
     *
     * @param allocationId 命名空间分配记录标识
     */
    private PlatformTenantNamespace allocate(AllocationCreateRequest req, String allocationId, boolean requested, String namespaceUid,
                                             Consumer<String> configureQuota) {
        PlatformTenant tenant = requireEnabledTenant(req.getTenantId());
        requireEnabledCluster(req.getClusterId());
        PlatformRbacTemplate template = resolveTemplate(req.getRoleTemplateId());

        // 一个命名空间只能归属一个租户（spec 2026-10-31 §3.2）。原来这里只挡"同一租户重复分配"，
        // 唯一键 V2026_10_31_3 才是真正的兜底 —— 但它要手工重放，所以代码里也先判一次：
        // 否则用户撞上的是 SQL 的 Duplicate entry，既看不懂、也定位不到是哪一步。
        List<PlatformTenantNamespace> holders =
                allocationMapper.selectByClusterAndNs(req.getClusterId(), req.getNamespace());
        // 只有同一租户的唯一占用记录与传入的分配 ID 一致时，才按原分配继续执行。
        boolean resuming = allocationId != null && holders.size() == 1 && allocationId.equals(holders.getFirst().getId())
                && tenant.getId().equals(holders.getFirst().getTenantId());
        if (!requested && !resuming && allocationId != null) {
            throw new IllegalStateException("原分配已失效，请刷新");
        }
        if (!holders.isEmpty() && !resuming) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_ALREADY_ALLOCATED,
                    "命名空间「" + req.getNamespace() + "」已分配给" + describeHolder(holders.get(0)));
        }
        K8sNaming.validateRawName(req.getNamespace(), "", "namespace");
        if (req.getExpiresAt() != null && req.getExpiresAt() <= System.currentTimeMillis()) {
            throw allocationValidation("截止时间必须晚于当前时间");
        }

        // 先写分配行：RoleBinding 端点的边界校验以分配表为前提
        PlatformTenantNamespace row = resuming ? holders.getFirst() : new PlatformTenantNamespace();
        row.setId(allocationId == null ? ULIDGenerator.generateULID() : allocationId);
        row.setTenantId(tenant.getId());
        row.setClusterId(req.getClusterId());
        row.setNamespace(req.getNamespace());
        row.setRoleTemplateId(template.getId());
        row.setExpiresAt(req.getExpiresAt());
        if (!requested && resuming && invalidSystemAssignment(req, tenant)) {
            throw new IllegalStateException("系统空间仅允许由平台默认租户（tn-default）长期代管");
        }
        if (!requested && !resuming) {
            Adoption impact = preview(req);
            if (!impact.conflicts().isEmpty()) {
                throw allocationValidation("无法分配，" + String.join("、", impact.conflicts()));
            }
            if (!Objects.equals(req.getExpectedUid(), impact.uid())) {
                throw allocationValidation("请重新预览命名空间，核对资源归属后再确认分配");
            }
            if (impact.uid() != null && !req.getNamespace().equals(req.getConfirmation())) {
                throw allocationValidation("请输入完整的命名空间名称「" + req.getNamespace() + "」确认分配");
            }
            row.setNamespaceUid(impact.uid());
        }
        if (requested) {
            if (resuming && !Set.of("ALLOCATION_FAILED","ALLOCATING","ACTIVE").contains(row.getLifecycle())) {
                throw new IllegalStateException("分配已进入回收流程");
            }
            namespaceService.assertTenantNamespaceName(req.getNamespace());
            if (namespaceUid != null && row.getNamespaceUid() != null && !namespaceUid.equals(row.getNamespaceUid())) {
                throw new IllegalStateException("分配的空间已被重建");
            }
            String uid = adminClient.ensureRequestedNamespace(req.getClusterId(), req.getNamespace(), allocationId,
                    namespaceUid != null ? namespaceUid : row.getNamespaceUid());
            if (uid == null || uid.isBlank()) {
                throw new IllegalStateException("无法确认申请创建的命名空间 UID");
            }
            row.setNamespaceUid(uid);
            if (configureQuota != null) {
                configureQuota.accept(uid);
            }
        }
        long attemptAt = System.currentTimeMillis();
        if (!resuming) {
            row.setLifecycleAttemptAt(attemptAt);
            row.setLifecycle("ALLOCATING");
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                clusterMapper.lockLifecycle(req.getClusterId());
                adminClient.checkCaStorage(req.getClusterId(), req.getNamespace());
                if (tenantMapper.lockEnabled(tenant.getId()) == null) {
                    throw new IllegalStateException("租户已禁用或删除");
                }
                allocationMapper.insert(row);
            });
        } else if ("ACTIVE".equals(row.getLifecycle()) && requested) {
            // 审批执行可能在授权后、配额写入前中断。仅继续原申请的后续步骤。
            return row;
        } else if (allocationMapper.claimRetry(allocationId, attemptAt) != 1) {
            throw new IllegalStateException("分配状态已变化或仍在执行，请稍后再试");
        }
        try {
            if (row.getNamespaceUid() == null) {
                String uid = adminClient.ensureRequestedNamespace(req.getClusterId(),req.getNamespace(),row.getId(),null);
                // 将命名空间 UID 绑定到本次分配尝试，旧任务不能覆盖后来重试的结果。
                if (uid == null || uid.isBlank() || allocationMapper.bindUid(row.getId(), uid, attemptAt) != 1) {
                    throw new IllegalStateException("无法记录分配的空间 UID");
                }
                row.setNamespaceUid(uid);
            }
            if (!row.getNamespaceUid().equals(adminClient.namespaceUid(req.getClusterId(), req.getNamespace()))) {
                throw new IllegalStateException("原空间不存在或已被重建，请核对后再试");
            }
            namespaceService.ensureDefaultLimitRange(req.getClusterId(), req.getNamespace());
            provisioning.syncClusterRole(req.getClusterId(),
                    K8sNaming.templateClusterRole(template.getName()), provisioning.parseRules(template.getRules()));
            adminClient.ensureTenantSa(req.getClusterId(), tenant.getServiceAccount());
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                // 授权前重新锁定分配记录。执行时间戳标识本轮分配，UID 标识本轮使用的命名空间。
                PlatformTenantNamespace current = allocationMapper.lock(row.getId());
                if (current == null || !"ALLOCATING".equals(current.getLifecycle())
                        || !Objects.equals(current.getLifecycleAttemptAt(), attemptAt)
                        || !row.getNamespaceUid().equals(current.getNamespaceUid())) {
                    throw new IllegalStateException("本次分配已被其他任务接替，请刷新");
                }
                // 数据库记录通过校验后，再向集群确认同名空间没有被替换。
                if (!row.getNamespaceUid().equals(adminClient.namespaceUid(row.getClusterId(), row.getNamespace()))) {
                    throw new IllegalStateException("授权前空间已改变，请核实原空间 UID");
                }
                adminClient.ensureAllocationLabel(row.getId());
                provisioning.ensureRoleBinding(req.getClusterId(), tenant.getId(), req.getNamespace(),
                        tenant.getServiceAccount(), template.getName());
                pullSecrets.ensureQuietly(req.getClusterId(), tenant.getId(), req.getNamespace());
                // 仅允许当前尝试把分配标记为生效，更新未命中时不能继续按成功处理。
                if (allocationMapper.finishAllocation(row.getId(), attemptAt, "ACTIVE", null) != 1) {
                    throw new IllegalStateException("本次分配已被其他任务接替，请刷新");
                }
            });
            row.setLifecycle("ACTIVE");
            row.setLifecycleError(null);
        } catch (Exception e) {
            String reason = Objects.toString(e.getMessage(),"分配失败");
            allocationMapper.finishAllocation(row.getId(), attemptAt, "ALLOCATION_FAILED", reason.substring(0,Math.min(990,reason.length())));
            throw e;
        }
        log.info("分配命名空间：租户 {} 集群 {} ns {}", tenant.getId(), req.getClusterId(), req.getNamespace());
        return row;
    }

    /**
     * 分配列表。租户边界（不变量 5）：token 带 tenantInfo（自管身份，含仅持 tenant:overview:view
     * 经 perm_alloc_list_self 进入本端点的成员）时，强制查询 token 租户——入参 tenantId 一律被覆盖，
     * 不得列其他租户。无租户 claim 的 admin/base token（代管）保持原过滤语义。
     */
    public List<PlatformTenantNamespace> list(AllocationQueryRequest req) {
        TokenUserInfo info = authContext.current();
        String tokenTenantId = (info != null && info.getTenantInfo() != null) ? info.getTenantInfo().getTenantId() : null;
        if (StringUtils.hasText(tokenTenantId)) {
            return allocationMapper.listByTenantWithClusterName(tokenTenantId);
        }
        if (StringUtils.hasText(req.getTenantId())) {
            return allocationMapper.listByTenantWithClusterName(req.getTenantId());
        }
        if (StringUtils.hasText(req.getClusterId())) {
            return allocationMapper.listByCluster(req.getClusterId());
        }
        return allocationMapper.listAll();
    }

    private PlatformRbacTemplate resolveTemplate(String roleTemplateId) {
        if (StringUtils.hasText(roleTemplateId)) {
            PlatformRbacTemplate template = templateMapper.selectByPrimaryKey(roleTemplateId);
            if (template == null) {
                throw new CloudPlatformException(EnumResponseType.RBAC_TEMPLATE_NOT_EXIST);
            }
            return template;
        }
        // 缺省使用内置模板
        return templateMapper.listAll().stream()
                .filter(t -> t.getBuiltIn() == 1)
                .findFirst()
                .orElseThrow(() -> new CloudPlatformException(EnumResponseType.RBAC_TEMPLATE_NOT_EXIST));
    }

    private PlatformTenant requireEnabledTenant(String tenantId) {
        PlatformTenant tenant = tenantMapper.selectByPrimaryKey(tenantId);
        if (tenant == null) {
            throw new CloudPlatformException(EnumResponseType.TENANT_NOT_EXIST);
        }
        if (tenant.getStatus() == null || tenant.getStatus() != 1) {
            throw new CloudPlatformException(EnumResponseType.TENANT_DISABLED);
        }
        return tenant;
    }

    private void requireEnabledCluster(String clusterId) {
        K8sCluster cluster = clusterMapper.selectByPrimaryKey(clusterId);
        if (cluster == null || cluster.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        }
        if (cluster.getEnabled() != 1) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_DISABLED);
        }
    }
}

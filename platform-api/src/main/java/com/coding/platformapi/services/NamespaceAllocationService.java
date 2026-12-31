package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.security.AuthContext;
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
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 处理平台手动分配、申请开通及原分配重试。授权前先提交分配记录，再按空间 UID 和执行时间戳复核。
 * 资源准备或授权失败时保留记录，重试只能继续原目标。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NamespaceAllocationService {

    private static final int MAX_ALLOCATION_ERROR_LENGTH = 990;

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
        // 先确认接管目标租户已启用，后续还要用租户信息判断能否代管系统空间。
        PlatformTenant tenant = requireEnabledTenant(req.getTenantId());
        // 在读取现有空间和归属信息前确认目标集群已启用。
        requireEnabledCluster(req.getClusterId());
        // 按请求中的原始空间名校验，避免名称转换后指向其他空间。
        K8sNaming.validateRawName(req.getNamespace(), "", "namespace");
        if (!allocationMapper.selectByClusterAndNs(req.getClusterId(),req.getNamespace()).isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_ALREADY_ALLOCATED, "该命名空间已有分配或正在回收");
        }
        PlatformTenantNamespace scope = new PlatformTenantNamespace();
        scope.setClusterId(req.getClusterId());
        scope.setNamespace(req.getNamespace());
        // 汇总平台台账中与本次接管冲突的资源，供预览展示。
        ArrayList<String> conflicts = new ArrayList<>(allocationMapper.adoptionConflicts(scope));
        if (invalidSystemAssignment(req, tenant)) {
            conflicts.add("系统空间仅允许由平台默认租户（tn-default）长期代管");
        }
        // 用实时 UID 判断空间是否已经存在，不存在时仅返回已识别的台账冲突。
        String uid = adminClient.namespaceUid(req.getClusterId(),req.getNamespace());
        if (uid == null) {
            return new Adoption(null,0,List.of(),List.of(),List.of(),conflicts);
        }
        // 对已存在的空间读取资源影响清单，并比对两次读取的 UID 防止同名重建。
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

    /** 仅平台视图可重试手动分配。申请开通的空间须从原申请继续执行。 */
    public PlatformTenantNamespace retry(String id) {
        if (authContext.hatTenantId() != null) {
            throw new IllegalArgumentException("请在平台视图操作");
        }
        // 先按原分配 ID 查找目标，再排除由审批流程管理的分配。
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
        // 手动重试使用原分配的身份和模板，不能借重试变更目标。
        return allocate(req, id, false, row.getNamespaceUid(), null);
    }

    /** 手动新建或接管命名空间，提交时重新检查空间归属和用户确认信息。 */
    public PlatformTenantNamespace create(AllocationCreateRequest req) {
        // 手动新建没有原分配 ID，空间 UID 由本次预览确定。
        return allocate(req, null, false, null, null);
    }

    /**
     * 按申请记录分配命名空间。挂起外层审批事务，保留分配流程自身的提交点。
     *
     * @param req 审核通过的分配目标
     * @param allocationId 申请 ID，同时用作分配 ID
     * @return 已生效的分配记录
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PlatformTenantNamespace createForRequest(AllocationCreateRequest req, String allocationId) {
        // 普通审批沿用申请 ID，重试时从原分配读取 UID。
        return allocate(req, allocationId, true, null, null);
    }

    /**
     * 挂起外层审批事务，先核对申请的空间 UID 和 GPU 配额，再继续分配。
     *
     * @param req 审核通过的分配目标
     * @param allocationId 申请 ID，同时用作分配 ID
     * @param namespaceUid 审批执行时已保存的命名空间 UID
     * @param configureQuota 使用实际 UID 配置 GPU 配额的回调
     * @return 已生效的分配记录
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PlatformTenantNamespace createWithGpuQuota(AllocationCreateRequest req, String allocationId,
                                                      String namespaceUid, Consumer<String> configureQuota) {
        // GPU 审批还要校验申请保存的 UID，并将实际 UID 传给配额回调。
        return allocate(req, allocationId, true, namespaceUid, configureQuota);
    }

    /**
     * 手动分配、审批和重试共用的入口。插入或认领成功后，才允许本轮任务记录失败。
     *
     * @param req 分配目标、角色模板、截止时间及手动接管确认信息
     * @param allocationId 审批或重试使用的原分配 ID，手动新建时为空
     * @param requested 是否从空间申请流程进入
     * @param namespaceUid GPU 审批或手动重试传入的空间 UID，仅审批分支使用
     * @param configureQuota 审批确认 UID 后执行的配额操作，无 GPU 配额时为空
     * @return 已生效的分配记录
     */
    private PlatformTenantNamespace allocate(AllocationCreateRequest req, String allocationId, boolean requested,
                                             String namespaceUid, Consumer<String> configureQuota) {
        // 先确认租户可用，后续授权使用该租户固定的服务账号。
        PlatformTenant tenant = requireEnabledTenant(req.getTenantId());
        // 集群已删除或禁用时，不再查询模板和空间归属。
        requireEnabledCluster(req.getClusterId());
        // 未指定模板时沿用内置模板，解析失败优先于分配冲突。
        PlatformRbacTemplate template = resolveTemplate(req.getRoleTemplateId());

        // 审批首次执行也有分配 ID，只有查到同一租户的原记录才算续跑。
        PlatformTenantNamespace existing = resolveExistingAllocation(req, allocationId, tenant, requested);
        boolean resuming = existing != null;
        // 校验名称及有效期，准备本次台账数据，保留原记录的 UID 与生命周期。
        PlatformTenantNamespace row = prepareAllocation(req, allocationId, existing, tenant, template);
        if (requested) {
            // 已生效的审批也先确认空间身份，有 GPU 配额回调时一并执行。
            prepareRequestedNamespace(row, allocationId, resuming, namespaceUid, configureQuota);
        } else {
            // 首次手动分配重新预览，重试只复核系统空间代管限制。
            validateManualAllocation(req, row, tenant, resuming);
        }

        // 从插入或认领到最终状态更新，始终使用同一个时间戳识别本轮任务。
        long attemptAt = System.currentTimeMillis();
        if (!resuming) {
            // 先提交分配记录，RoleBinding 端点会据此校验空间归属。
            insertAllocation(req, row, tenant, attemptAt);
        } else if ("ACTIVE".equals(row.getLifecycle()) && requested) {
            // 原审批可能在授权后中断，返回已生效的记录供申请流程继续，不重复授权。
            return row;
        } else if (allocationMapper.claimRetry(allocationId, attemptAt) != 1) {
            // 仅失败或超时的分配可被认领。未取得执行权时不能回写失败状态。
            throw new IllegalStateException("分配状态已变化或仍在执行，请稍后再试");
        }

        try {
            // 未绑定时创建或确认空间，已有 UID 时禁止接管同名重建的空间。
            ensureNamespaceUid(req, row, attemptAt);
            // 首次分配已提交台账，重试已取得执行权。资源准备不占用后续授权的行锁。
            prepareNamespaceResources(req, tenant, template);
            // 锁内复核执行权和空间身份，再授权和写入生效状态。
            authorizeAndActivate(req, row, tenant, template, attemptAt);
            row.setLifecycle("ACTIVE");
            row.setLifecycleError(null);
        } catch (Exception e) {
            // 保留分配记录供重试。授权事务失败时，回滚结束后再按本轮时间戳写入错误。
            markAllocationFailed(row, attemptAt, e);
            throw e;
        }
        log.info("分配命名空间：租户 {} 集群 {} ns {}", tenant.getId(), req.getClusterId(), req.getNamespace());
        return row;
    }

    /** 只有分配 ID 和租户都匹配唯一占用记录时才允许沿用。没有占用记录时仅新建和首次审批可继续。 */
    private PlatformTenantNamespace resolveExistingAllocation(AllocationCreateRequest req, String allocationId,
                                                               PlatformTenant tenant, boolean requested) {
        // 先查同一集群的全部占用记录，给出归属提示。并发插入仍由集群和空间的唯一键限制。
        List<PlatformTenantNamespace> holders =
                allocationMapper.selectByClusterAndNs(req.getClusterId(), req.getNamespace());
        if (allocationId != null && holders.size() == 1 && allocationId.equals(holders.getFirst().getId())
                && tenant.getId().equals(holders.getFirst().getTenantId())) {
            return holders.getFirst();
        }
        // 手动重试不能在原记录消失后重新创建，也不能接替其他租户的记录。
        if (!requested && allocationId != null) {
            throw new IllegalStateException("原分配已失效，请刷新");
        }
        if (!holders.isEmpty()) {
            // 冲突提示使用占用租户的名称，查不到名称时保留租户 ID。
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_ALREADY_ALLOCATED,
                    "命名空间「" + req.getNamespace() + "」已分配给" + describeHolder(holders.get(0)));
        }
        return null;
    }

    /** 归属检查通过后校验原始名称和截止时间。手动新建生成 ID，审批及重试沿用传入的 ID。 */
    private static PlatformTenantNamespace prepareAllocation(AllocationCreateRequest req, String allocationId,
                                                              PlatformTenantNamespace existing, PlatformTenant tenant,
                                                              PlatformRbacTemplate template) {
        // 分配直接使用传入的空间名，不为校验附加资源名前缀。
        K8sNaming.validateRawName(req.getNamespace(), "", "namespace");
        if (req.getExpiresAt() != null && req.getExpiresAt() <= System.currentTimeMillis()) {
            throw allocationValidation("截止时间必须晚于当前时间");
        }

        PlatformTenantNamespace row = existing == null ? new PlatformTenantNamespace() : existing;
        row.setId(allocationId == null ? ULIDGenerator.generateULID() : allocationId);
        row.setTenantId(tenant.getId());
        row.setClusterId(req.getClusterId());
        row.setNamespace(req.getNamespace());
        row.setRoleTemplateId(template.getId());
        row.setExpiresAt(req.getExpiresAt());
        return row;
    }

    /** 手动接管已有空间须确认名称和 UID，重试则沿用原记录的空间身份。 */
    private void validateManualAllocation(AllocationCreateRequest req, PlatformTenantNamespace row,
                                          PlatformTenant tenant, boolean resuming) {
        if (resuming) {
            // 重试跳过预览，仍需按固定服务账号和截止时间判断能否代管系统空间。
            if (invalidSystemAssignment(req, tenant)) {
                throw new IllegalStateException("系统空间仅允许由平台默认租户（tn-default）长期代管");
            }
            return;
        }

        // 提交时重新检查占用和资源冲突，不能只信任上一次预览结果。
        Adoption impact = preview(req);
        if (!impact.conflicts().isEmpty()) {
            throw allocationValidation("无法分配，" + String.join("、", impact.conflicts()));
        }
        // 包括从不存在变为已创建的情况，UID 不一致时要求重新预览。
        if (!Objects.equals(req.getExpectedUid(), impact.uid())) {
            throw allocationValidation("请重新预览命名空间，核对资源归属后再确认分配");
        }
        if (impact.uid() != null && !req.getNamespace().equals(req.getConfirmation())) {
            throw allocationValidation("请输入完整的命名空间名称「" + req.getNamespace() + "」确认分配");
        }
        row.setNamespaceUid(impact.uid());
    }

    /** 审批按原申请 ID 确认命名空间。UID 或配额检查失败时尚未插入或认领分配。 */
    private void prepareRequestedNamespace(PlatformTenantNamespace row, String allocationId, boolean resuming,
                                           String namespaceUid, Consumer<String> configureQuota) {
        // 已进入回收的空间不能通过重新执行审批恢复授权。
        if (resuming && !Set.of("ALLOCATION_FAILED", "ALLOCATING", "ACTIVE").contains(row.getLifecycle())) {
            throw new IllegalStateException("分配已进入回收流程");
        }
        // 申请开通的空间必须符合租户空间命名限制。
        namespaceService.assertTenantNamespaceName(row.getNamespace());
        if (namespaceUid != null && row.getNamespaceUid() != null && !namespaceUid.equals(row.getNamespaceUid())) {
            throw new IllegalStateException("分配的空间已被重建");
        }
        // 优先使用申请确认的 UID，未指定时沿用台账 UID。
        String expectedUid = namespaceUid != null ? namespaceUid : row.getNamespaceUid();
        // 执行面按申请 ID 核对归属，只有未指定预期 UID 时才允许创建新空间。
        String uid = adminClient.ensureRequestedNamespace(row.getClusterId(), row.getNamespace(), allocationId,
                expectedUid);
        if (uid == null || uid.isBlank()) {
            throw new IllegalStateException("无法确认申请创建的命名空间 UID");
        }
        row.setNamespaceUid(uid);
        if (configureQuota != null) {
            // 配额按实际 UID 写入，回调异常直接交给审批流程，此时还不能回写分配失败。
            configureQuota.accept(uid);
        }
    }

    /** 新分配的首段事务。先锁集群并检查 CA 存储，再锁定仍启用的租户，最后写入分配记录。 */
    private void insertAllocation(AllocationCreateRequest req, PlatformTenantNamespace row, PlatformTenant tenant,
                                  long attemptAt) {
        row.setLifecycleAttemptAt(attemptAt);
        row.setLifecycle("ALLOCATING");
        // 首段事务只负责取得占用记录，命名空间资源初始化在事务结束后执行。
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            // 集群生命周期锁覆盖 CA 存储检查和分配记录插入。
            clusterMapper.lockLifecycle(req.getClusterId());
            // 占用 CA 存储的空间不能分给租户。
            adminClient.checkCaStorage(req.getClusterId(), req.getNamespace());
            // 首次查询后租户可能已被禁用或删除，插入前再次加锁确认。
            if (tenantMapper.lockEnabled(tenant.getId()) == null) {
                throw new IllegalStateException("租户已禁用或删除");
            }
            // 同名并发插入由唯一键裁决，失败方不能进入后续授权。
            allocationMapper.insert(row);
        });
    }

    /** 仅缺少 UID 时才按分配 ID 准备空间。所有路径都要在初始化资源前核对集群中的实际 UID。 */
    private void ensureNamespaceUid(AllocationCreateRequest req, PlatformTenantNamespace row, long attemptAt) {
        if (row.getNamespaceUid() == null) {
            // 首次创建或上次创建后中断时，执行面通过分配 ID 确认空间属于本次分配。
            String uid = adminClient.ensureRequestedNamespace(
                    req.getClusterId(), req.getNamespace(), row.getId(), null);
            // UID 为空时不写库，条件更新未命中时禁止旧任务继续准备资源。
            if (uid == null || uid.isBlank() || allocationMapper.bindUid(row.getId(), uid, attemptAt) != 1) {
                throw new IllegalStateException("无法记录分配的空间 UID");
            }
            row.setNamespaceUid(uid);
        }
        // 同名空间可能已被删除重建，不能把原记录指向替代空间。
        if (!row.getNamespaceUid().equals(adminClient.namespaceUid(req.getClusterId(), req.getNamespace()))) {
            throw new IllegalStateException("原空间不存在或已被重建，请核对后再试");
        }
    }

    /** 初始化资源时不持有授权事务的分配行锁。角色同步或服务账号创建失败时不进入授权。 */
    private void prepareNamespaceResources(AllocationCreateRequest req, PlatformTenant tenant,
                                           PlatformRbacTemplate template) {
        // 为容器补齐默认资源限制，创建失败由命名空间服务告警后继续。
        namespaceService.ensureDefaultLimitRange(req.getClusterId(), req.getNamespace());
        // 用模板名称生成集群角色名，按模板规则同步后再绑定到租户。
        provisioning.syncClusterRole(req.getClusterId(),
                K8sNaming.templateClusterRole(template.getName()), provisioning.parseRules(template.getRules()));
        // RoleBinding 引用租户固定的服务账号，授权前确保该账号已存在。
        adminClient.ensureTenantSa(req.getClusterId(), tenant.getServiceAccount());
    }

    /** 授权事务持有分配行锁，直至本轮任务完成生效状态更新。 */
    private void authorizeAndActivate(AllocationCreateRequest req, PlatformTenantNamespace row, PlatformTenant tenant,
                                      PlatformRbacTemplate template, long attemptAt) {
        // 从加锁复核到写入 ACTIVE 共用同一事务，提交成功后调用方才更新返回对象。
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            // 资源准备期间可能发生重试接替。状态、执行时间戳和台账 UID 必须同时匹配。
            PlatformTenantNamespace current = allocationMapper.lock(row.getId());
            if (current == null || !"ALLOCATING".equals(current.getLifecycle())
                    || !Objects.equals(current.getLifecycleAttemptAt(), attemptAt)
                    || !row.getNamespaceUid().equals(current.getNamespaceUid())) {
                throw new IllegalStateException("本次分配已被其他任务接替，请刷新");
            }
            // 行锁只能保护台账，写入标签和权限前还要向集群再次确认空间身份。
            if (!row.getNamespaceUid().equals(adminClient.namespaceUid(row.getClusterId(), row.getNamespace()))) {
                throw new IllegalStateException("授权前空间已改变，请核实原空间 UID");
            }
            // 先补齐空间上的分配标识，再授予租户账号访问权限。
            adminClient.ensureAllocationLabel(row.getId());
            // 将本次同步的模板角色绑定到租户服务账号。
            provisioning.ensureRoleBinding(req.getClusterId(), tenant.getId(), req.getNamespace(),
                    tenant.getServiceAccount(), template.getName());
            // 镜像拉取凭据按需下发，下发失败只告警，不阻止分配生效。
            pullSecrets.ensureQuietly(req.getClusterId(), tenant.getId(), req.getNamespace());
            // 即使集群侧授权成功，只有本轮条件更新命中一行才能返回成功。
            if (allocationMapper.finishAllocation(row.getId(), attemptAt, "ACTIVE", null) != 1) {
                throw new IllegalStateException("本次分配已被其他任务接替，请刷新");
            }
        });
    }

    /** 只更新仍属于本轮的分配。已被接替时允许更新零行，不覆盖新任务的状态。 */
    private void markAllocationFailed(PlatformTenantNamespace row, long attemptAt, Exception failure) {
        log.warn("命名空间分配未完成，批次={}", attemptAt, FailureDiagnostics.diagnostic(failure));
        // 台账只写业务原因，原始异常由调用方继续抛出。
        String reason = NamespaceFailureMessages.allocation(failure.getMessage());
        String message = reason.substring(0, Math.min(MAX_ALLOCATION_ERROR_LENGTH, reason.length()));
        // 条件更新只匹配本轮时间戳，任务已被接替时保留新任务的状态。
        allocationMapper.finishAllocation(row.getId(), attemptAt, "ALLOCATION_FAILED", message);
    }

    /**
     * 分配列表。租户边界（不变量 5）：token 带 tenantInfo（自管身份，含仅持 tenant:overview:view
     * 经 perm_alloc_list_self 进入本端点的成员）时，强制查询 token 租户——入参 tenantId 一律被覆盖，
     * 不得列其他租户。无租户 claim 的 admin/base token（代管）保持原过滤语义。
     */
    public List<PlatformTenantNamespace> list(AllocationQueryRequest req) {
        // 先按令牌和查询条件限制数据范围，再在返回对象中处理历史异常。
        return visibleAllocations(req).stream().map(NamespaceFailureMessages::allocationView).toList();
    }

    private List<PlatformTenantNamespace> visibleAllocations(AllocationQueryRequest req) {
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

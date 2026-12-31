package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
import com.coding.common.models.k8s.dto.ResourceQuotaUsedDTO;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.security.AuthContext;
import com.coding.common.utils.K8sNaming;
import com.coding.data.mapper.auth.*;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.NamespaceRequest.GpuItem;
import com.coding.data.models.auth.NamespaceRequest.QuotaItem;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.AllocationCreateRequest;
import com.coding.platformapi.models.NamespaceQuotaUpsertRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanWrapperImpl;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import java.util.Objects;
import java.util.Set;

/** 处理命名空间申请、审核、扩容和回收，关联租户与实际分配记录。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NamespaceRequestService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** 申请校验和历史失败提示共用同一组允许展示的常规配额键。 */
    static final Set<String> QUOTAS = Set.of("requestsCpu", "limitsCpu", "requestsMemory", "limitsMemory",
            "pods", "persistentVolumeClaims");
    private final AuthContext auth;
    private final NamespaceRequestMapper requests;
    private final PlatformTenantNamespaceMapper allocations;
    private final NamespaceAllocationService allocationService;
    private final NamespaceService namespaces;
    private final K8sLifecycleClient lifecycle;
    private final TransactionTemplate transaction;

    private final NamespaceGpuRequests gpu;
    /**
     * 查询 GPU 选项的集群与分配范围。
     *
     * @param clusterId 集群标识
     * @param allocationId 命名空间分配记录标识
     */
    @Schema(description = "查询 GPU 申请选项的集群与命名空间分配范围")
    public record GpuScope(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间分配记录标识") String allocationId) {}

    /** 查询命名空间申请可选的 GPU 规格。 */
    public GpuRequestOptions gpuOptions(GpuScope scope) {
        String tenant = auth.hatTenantId();
        if (tenant == null) {
            throw new IllegalArgumentException("需要租户身份");
        }
        if (scope.allocationId() == null) {
            if (requests.clusterChoices().stream().noneMatch(c -> c.clusterId().equals(scope.clusterId()))) {
                throw new IllegalArgumentException("目标集群不可用");
            }
            return gpu.options(scope.clusterId(),null);
        }
        PlatformTenantNamespace row = allocations.selectByPrimaryKey(scope.allocationId());
        if (row == null || !tenant.equals(row.getTenantId())) {
            throw new IllegalArgumentException("空间分配不存在");
        }
        GpuRequestOptions options = gpu.options(row.getClusterId(),row.getNamespace());
        if (row.getNamespaceUid() != null && !row.getNamespaceUid().equals(options.namespaceUid())) {
            throw new IllegalArgumentException("空间分配 UID 已变更");
        }
        return options;
    }

    /** 查询待审批申请的 GPU 配置选项。 */
    public GpuRequestOptions reviewGpu(String id) {
        requireAdmin();
        NamespaceRequest r = requests.findForComparison(id);
        if (r == null) {
            throw new IllegalArgumentException("申请不存在");
        }
        GpuRequestOptions result =
                gpu.options(r.getClusterId(), "OPEN".equals(r.getKind()) && r.getGpuNamespaceUid() == null && r.getAllocationId() == null ? null : r.getNamespace());
        if (r.getGpuNamespaceUid() != null && !r.getGpuNamespaceUid().equals(result.namespaceUid())) {
            throw new IllegalArgumentException("原申请关联的命名空间已变更");
        }
        return result;
    }

    /**
     * 申请审核结论及原因。
     *
     * @param id 申请记录标识
     * @param approve 是否批准
     * @param reason 审核理由
     * @param retry 是否重试
     */
    @Schema(description = "命名空间申请的审核结论与原因")
    public record Review(
            @Schema(description = "申请记录标识") String id,
            @Schema(description = "是否批准") boolean approve,
            @Schema(description = "审核理由") String reason,
            @Schema(description = "是否重试") boolean retry) {}

    /** 查询可供申请的集群。 */
    public List<NamespaceRequestMapper.ClusterChoice> clusterChoices() {
        if (auth.hatTenantId() == null) {
            throw new IllegalArgumentException("需要租户身份");
        }
        return requests.clusterChoices();
    }
    /**
     * 命名空间回收操作的目标标识和确认信息。
     *
     * @param allocationId 命名空间分配记录标识
     * @param uid 待回收命名空间的 UID
     * @param confirmation 回收确认信息
     * @param lifecycle 生命周期阶段
     * @param expiresAt 到期时间
     */
    @Schema(description = "命名空间回收目标及操作确认信息")
    public record Recovery(
            @Schema(description = "命名空间分配记录标识") String allocationId,
            @Schema(description = "待回收命名空间的 UID") String uid,
            @Schema(description = "回收确认信息") String confirmation,
            @Schema(description = "生命周期阶段") String lifecycle,
            @Schema(description = "到期时间") Long expiresAt) {}

    /**
     * 在同一事务内校验并提交开通、扩容或续期申请。相同内容的重试沿用已写入的申请。
     *
     * @param r 待提交的申请，提交时回填当前租户、申请人和平台申请 ID
     */
    @Transactional
    public void submit(NamespaceRequest r) {
        String tenant = auth.hatTenantId();
        if (tenant == null || r.getId() == null || !r.getId().matches("[a-zA-Z0-9-]{16,64}")
                || r.getPurpose() == null || r.getPurpose().isBlank() || r.getPurpose().length() > 1000) {
            throw new IllegalArgumentException("需要租户身份、提交标识及申请原因");
        }
        // 租户和申请人取自当前身份，覆盖表单传入的值。
        r.setTenantId(tenant);
        r.setApplicant(auth.current().getUsername());
        // 同一租户、同一申请人用原提交标识重试时，必须生成相同的申请 ID。
        String submissionKey = tenant + "|" + r.getApplicant() + "|" + r.getId();
        r.setId(UUID.nameUUIDFromBytes(submissionKey.getBytes(StandardCharsets.UTF_8)).toString());
        // 响应丢失后可重试原表单。命中时直接核对已提交内容，避免再次访问执行面。
        if (requests.submitted(r.getId()) != null) {
            // 以同一提交标识查回原申请，内容一致才按重复提交返回。
            requireSameSubmission(r, requests.findForComparison(r.getId()));
            return;
        }

        // 重新提交先锁定并核对原申请，再校验本次申请类型。
        validateResubmission(r, tenant);
        r.setPreviousExpiresAt(null);
        if (r.getKind() == null || !Set.of("OPEN", "EXPAND", "RENEW").contains(r.getKind())) {
            throw new IllegalArgumentException("申请类型无效");
        }
        boolean opening = "OPEN".equals(r.getKind());
        if (opening) {
            // 只校验目标和集群实际占用，暂不持有集群行锁。
            checkOpenTarget(r);
        } else {
            // 扩容和续期以原分配为准，回填实际集群、空间和原到期时间。
            prepareExistingAllocation(r, tenant);
        }
        if (r.getExpiresAt() != null && r.getExpiresAt() <= System.currentTimeMillis()) {
            throw new IllegalArgumentException("申请期限已过");
        }

        // GPU 选项查询可能阻塞，放在集群行锁之前。实际执行仍须复核快照、额度和版本。
        prepareQuotas(r);
        // 新开空间在持锁状态下复核名称占用，命中同一次申请的重试时跳过重复写入。
        if (opening && !lockOpenName(r)) {
            return;
        }
        try {
            // 仅处理写入申请时的重复键冲突，其他步骤的异常继续交给事务处理。
            requests.insert(r);
        } catch (DuplicateKeyException e) {
            // 并发插入发生冲突时锁定同一 ID 的记录，仅接受本租户、本人已提交的申请。
            NamespaceRequest existing = requests.lock(r.getId());
            if (existing == null || !tenant.equals(existing.getTenantId())
                    || !r.getApplicant().equals(existing.getApplicant())) {
                throw e;
            }
            requireSameSubmission(r, existing);
        }
    }

    /** 三条重试路径共用核对规则。开通后的分配 ID、审批结果与 GPU 快照均由服务端生成。 */
    private void requireSameSubmission(NamespaceRequest request, NamespaceRequest saved) {
        if (saved == null || !Objects.equals(request.getTenantId(), saved.getTenantId())
                || !Objects.equals(request.getApplicant(), saved.getApplicant())
                || !Objects.equals(request.getKind(), saved.getKind())
                || !Objects.equals(request.getPurpose(), saved.getPurpose())
                || !Objects.equals(request.getSourceRequestId(), saved.getSourceRequestId())
                || !Objects.equals(request.getExpiresAt(), saved.getExpiresAt())) {
            throw submissionConflict();
        }
        // 续期和扩容按分配 ID 定位，不能比较由平台回填的集群和空间名称。
        boolean sameTarget = "OPEN".equals(request.getKind())
                ? Objects.equals(request.getClusterId(), saved.getClusterId())
                        && Objects.equals(request.getNamespace(), saved.getNamespace())
                : Objects.equals(request.getAllocationId(), saved.getAllocationId());
        // 补齐已保存的配额明细后比较申请数值，目标或配额不同都不能复用提交标识。
        if (!sameTarget || !requestedAmounts(request).equals(requestedAmounts(withQuotaItems(saved)))) {
            throw submissionConflict();
        }
    }

    /**
     * 只比较申请时的数值，去除数据库小数列和表单序列化产生的尾零。
     *
     * @param baseline 申请前的限额，开通时为空
     * @param target 申请的目标上限
     */
    private record RequestedAmount(BigDecimal baseline, BigDecimal target) {
        private RequestedAmount {
            baseline = baseline == null ? null : baseline.stripTrailingZeros();
            target = target == null ? null : target.stripTrailingZeros();
        }
    }

    /** 单项和列表按资源键比较，不依赖表单顺序，也不能让重复键覆盖不同的申请。 */
    private static Map<String, RequestedAmount> requestedAmounts(NamespaceRequest request) {
        if (request.getQuotaItems() != null && request.getQuotaKey() != null) {
            throw submissionConflict();
        }
        Map<String, RequestedAmount> amounts = new LinkedHashMap<>();
        for (QuotaItem item : quotaItems(request)) {
            if (item == null || item.key() == null || amounts.putIfAbsent("quota/" + item.key(),
                    new RequestedAmount(item.baseline(), item.targetValue())) != null) {
                throw submissionConflict();
            }
        }
        if (!hasGpu(request)) {
            return amounts;
        }
        for (GpuItem item : request.getGpuItems()) {
            if (item == null || item.specId() == null) {
                throw submissionConflict();
            }
            BigDecimal baseline = item.baseline() == null ? null : BigDecimal.valueOf(item.baseline());
            if (amounts.putIfAbsent("gpu/" + item.specId(), new RequestedAmount(baseline, item.targetValue())) != null) {
                throw submissionConflict();
            }
        }
        return amounts;
    }

    private static IllegalArgumentException submissionConflict() {
        return new IllegalArgumentException("该提交标识已用于其他申请内容，请先查看原申请，确认需要新申请时重新打开表单");
    }

    /** 仅允许在同一租户下，按本人已驳回或已结束执行的原申请重新提交同类申请。 */
    private void validateResubmission(NamespaceRequest request, String tenant) {
        if (request.getSourceRequestId() == null) {
            return;
        }
        // 持有原申请的行锁，避免核对归属和状态后、写入新申请前原记录被并发修改。
        NamespaceRequest source = requests.lock(request.getSourceRequestId());
        if (source == null || !tenant.equals(source.getTenantId()) || !request.getApplicant().equals(source.getApplicant())
                || !Set.of("REJECTED", "EXEC_CLOSED").contains(source.getStatus())
                || !Objects.equals(request.getKind(), source.getKind())) {
            throw new IllegalArgumentException("只能根据本人已驳回的申请重新提交");
        }
    }

    /** 校验新空间名称和目标集群，忽略表单传入的分配 ID，确保只查询开通范围的 GPU 选项。 */
    private void checkOpenTarget(NamespaceRequest request) {
        request.setAllocationId(null);
        String namespace = request.getNamespace();
        // 开通直接使用空间名，按无前缀的 Kubernetes 名称规则校验。
        K8sNaming.validateRawName(namespace, "", "namespace");
        String clusterId = request.getClusterId();
        // 仅允许在当前可申请的集群中检查空间名称。
        if (clusterId == null || requests.clusterChoices().stream().noneMatch(c -> c.clusterId().equals(clusterId))) {
            throw new IllegalArgumentException("请选择已启用的目标集群");
        }
        // 受保护的空间不能提交给执行面检查。
        namespaces.assertTenantNamespaceName(namespace);
        // 先检查集群中的实际占用情况，再取得数据库行锁。
        if (!lifecycle.namespaceNameAvailable(clusterId, namespace)) {
            throw new IllegalArgumentException("该命名空间名称已占用");
        }
    }

    /** 远程检查结束后复核集群与名称占用，持锁直到提交。相同申请已入库时无需再次写入。 */
    private boolean lockOpenName(NamespaceRequest request) {
        String clusterId = request.getClusterId();
        String namespace = request.getNamespace();
        // 加锁时再次确认集群仍然启用，锁保留至提交事务结束。
        if (requests.lockEnabledCluster(clusterId) == null) {
            throw new IllegalArgumentException("目标集群不可用");
        }
        // 同名开通处于待审批、执行中或执行失败时，只有本次提交的重试可以直接返回。
        String pendingId = requests.openInProgress(clusterId, namespace);
        if (request.getId().equals(pendingId)) {
            // 锁定读可见等待集群行锁期间已提交的记录，不能沿用首次查重的快照。
            requireSameSubmission(request, requests.lock(pendingId));
            return false;
        }
        // 任一租户已有分配，或其他申请已占用该名称，都不能再次开通。
        if (!allocations.selectByClusterAndNs(clusterId, namespace).isEmpty() || pendingId != null) {
            throw new IllegalArgumentException("该名称已有分配或开通申请，请查看申请记录或更换名称");
        }
        return true;
    }

    /** 扩容要求分配仍在生效，续期要求已有到期时间且新期限更晚。 */
    private void prepareExistingAllocation(NamespaceRequest request, String tenant) {
        // 分配不存在与跨租户访问使用相同提示，确认归属后才读取目标信息。
        PlatformTenantNamespace allocation = allocations.selectByPrimaryKey(request.getAllocationId());
        if (allocation == null || !tenant.equals(allocation.getTenantId())) {
            throw new IllegalArgumentException("空间分配不存在");
        }
        request.setPreviousExpiresAt(allocation.getExpiresAt());
        request.setNamespace(allocation.getNamespace());
        request.setClusterId(allocation.getClusterId());
        if ("RENEW".equals(request.getKind()) && (allocation.getExpiresAt() == null || request.getExpiresAt() == null
                || request.getExpiresAt() <= allocation.getExpiresAt())) {
            throw new IllegalArgumentException("请选择更晚的续期日期");
        }
        // 即使回收任务尚未更新 ACTIVE 状态，到期后也不再允许扩容。
        if ("EXPAND".equals(request.getKind()) && (!"ACTIVE".equals(allocation.getLifecycle()) || expired(allocation))) {
            throw new IllegalArgumentException("分配已到期或正在回收");
        }
    }

    /** 按提交格式校验普通配额，在逐项校验前固定 GPU 规格、原上限和版本。 */
    private void prepareQuotas(NamespaceRequest request) {
        List<QuotaItem> items = request.getQuotaItems();
        if (items != null && request.getQuotaKey() != null) {
            throw new IllegalArgumentException("配额请使用同一种提交格式");
        }
        // 单项和列表共用校验规则，落库时仍区分单项字段、空列表和非空列表。
        List<QuotaItem> requested = quotaItems(request);
        boolean expand = "EXPAND".equals(request.getKind());
        request.setGpuItemsJson(null);
        boolean wantsGpu = hasGpu(request);
        if (wantsGpu) {
            if ("RENEW".equals(request.getKind())) {
                throw new IllegalArgumentException("续期申请不能修改 GPU 配额");
            }
            // 开通按已启用集群查询，扩容按原分配复核租户及已记录的空间 UID。
            GpuRequestOptions options = gpuOptions(new GpuScope(request.getClusterId(), request.getAllocationId()));
            // 核对目标张数和原上限，使用执行面返回的规格与版本生成申请快照。
            request.setGpuItems(NamespaceGpuRequests.snapshot(request.getGpuItems(), options));
            request.setGpuItemsJson(JSON.writeValueAsString(request.getGpuItems()));
        }
        // 扩容可仅申请 GPU，续期不能同时修改普通配额。
        if ((expand && requested.isEmpty() && !wantsGpu) || ("RENEW".equals(request.getKind()) && !requested.isEmpty())) {
            throw new IllegalArgumentException("申请类型与配额内容不符");
        }

        Set<String> keys = new HashSet<>();
        for (QuotaItem item : requested) {
            if (item == null || item.key() == null || !QUOTAS.contains(item.key()) || !keys.add(item.key())) {
                throw new IllegalArgumentException("配额项无效或重复");
            }
            // 先按资源单位校验目标值，再与扩容前的上限比较。
            validateAmount(item.key(), item.targetValue());
            if (expand && (item.baseline() == null || item.baseline().signum() < 0
                    || item.targetValue().compareTo(item.baseline()) <= 0)) {
                throw new IllegalArgumentException("扩容目标必须高于当前上限");
            }
            if (!expand && item.baseline() != null) {
                throw new IllegalArgumentException("开通申请无需填写原配额");
            }
        }
        if (items != null) {
            // 列表只保存原值和申请目标，清除表单中的审批值，审批通过时再填入。
            List<QuotaItem> submitted = items.stream()
                    .map(item -> new QuotaItem(item.key(), item.baseline(), item.targetValue(), null)).toList();
            request.setQuotaItemsJson(JSON.writeValueAsString(submitted));
        }
    }

    /** 查询我提交的命名空间申请。 */
    public List<NamespaceRequest> mine() {
        // 同时按令牌租户和当前申请人查询，再为每条申请补齐配额明细。
        return requests.mine(auth.hatTenantId(), auth.current().getUsername()).stream().map(this::requestView).toList();
    }

    /** 查询即将到期的命名空间。 */
    @Transactional
    public List<PlatformTenantNamespace> reminders() {
        String tenant = auth.hatTenantId();
        if (tenant == null) {
            requireAdmin();
        }
        String recipient = auth.current().getUsername();
        long now = System.currentTimeMillis();
        return requests.soon(tenant).stream().filter(row -> requests.deliver(row.getId(),row.getExpiresAt(),
                row.getExpiresAt() - now <= 86_400_000L ? 1 : 7, recipient) == 1)
                .map(NamespaceFailureMessages::allocationView).toList();
    }

    /**
     * 列出命名空间申请。
     *
     * @param tenantId 租户标识
     */
    public List<NamespaceRequest> list(String tenantId) {
        requireAdmin();
        return requests.list(tenantId).stream().map(this::requestView).toList();
    }

    /** 查询等待审核的申请。 */
    public List<NamespaceRequest> reviewQueue(boolean pendingOnly) {
        requireAdmin();
        return requests.reviewQueue(pendingOnly).stream().map(this::requestView).toList();
    }

    /** 撤回命名空间申请。 */
    @Transactional
    public NamespaceRequest withdraw(String id) {
        NamespaceRequest r = requests.lock(id);
        String tenant = auth.hatTenantId();
        if (r == null || tenant == null || !tenant.equals(r.getTenantId()) || !auth.current().getUsername().equals(r.getApplicant())) {
            throw new IllegalArgumentException("申请不存在");
        }
        if ("PENDING".equals(r.getStatus())) {
            r.setStatus("WITHDRAWN");
            requests.reviewed(r);
        }
        return requestView(r);
    }

    /**
     * 审批事务先锁定申请并记录决定，提交后才按执行批次处理资源。
     * 事务回调返回的批次号仅用于本次执行。对外返回的是重新读取的申请记录。
     */
    public NamespaceRequest review(Review decision) {
        requireAdmin();
        String actor = auth.current().getUsername();
        Integer attempt = transaction.execute(tx -> {
            NamespaceRequest r = requests.lock(decision.id());
            if (r == null) {
                throw new IllegalArgumentException("申请不存在");
            }
            // 重试沿用原审批结果。此处 approve=false 表示结束失败的 GPU 执行，不会把申请改为驳回。
            if (decision.retry()) {
                // 重试和人工结束均在当前行锁与审批事务中处理。
                return reviewRetry(decision, r, actor);
            }
            if (!"PENDING".equals(r.getStatus())) {
                return null;
            }
            if (!decision.approve() && (decision.reason() == null || decision.reason().isBlank())) {
                throw new IllegalArgumentException("请填写驳回原因");
            }
            if (decision.reason() != null && decision.reason().length() > 1000) {
                throw new IllegalArgumentException("审批意见不能超过 1000 字");
            }
            if (decision.approve()) {
                if ("OPEN".equals(r.getKind()) && (r.getClusterId() == null || r.getClusterId().isBlank())) {
                    throw new IllegalArgumentException("旧申请缺少目标集群，请驳回后由申请人重新提交");
                }
                // 首次批准时已到期的申请仍留在待审批状态，不登记执行批次。
                requireBeforeDeadline(r, System.currentTimeMillis());
                withQuotaItems(r);
                // 仍在申请行锁内复核 GPU 供给和原空间身份，核准后再保存最终配额。
                confirmGpuForApproval(r);
                approveQuotaItems(r);
            }
            r.setExecutionAttempt(decision.approve() ? 1 : 0);
            r.setReviewedAt(new Date());
            r.setReviewer(actor);
            r.setReason(decision.reason());
            r.setStatus(decision.approve() ? "PROVISIONING" : "REJECTED");
            requests.reviewed(r);
            return decision.approve() ? r.getExecutionAttempt() : null;
        });
        // 审批事务提交后才执行，沿用原批次校验和待处理操作跟进机制。
        if (attempt != null && executeAttempt(decision.id(),attempt,actor)) {
            followPending(decision.id(),attempt,actor);
        }
        return transaction.execute(tx -> requestView(requests.lock(decision.id())));
    }

    /** 结束失败的 GPU 申请时不产生新批次，允许重试时只递增执行次数并切换状态。 */
    private Integer reviewRetry(Review decision, NamespaceRequest r, String actor) {
        if (!decision.approve()) {
            // 只有执行失败且包含 GPU 配额的申请可以在此结束，其他重试请求不改变状态。
            if (!"EXEC_FAILED".equals(r.getStatus()) || !hasGpu(withQuotaItems(r))) {
                return null;
            }
            if (decision.reason() == null || decision.reason().isBlank() || decision.reason().length() > 500) {
                throw new IllegalArgumentException("请填写 500 字以内的结束原因");
            }
            r.setStatus("EXEC_CLOSED");
            r.setExecutor(actor);
            // 人工结束时保留审批意见，旧记录中的技术异常不能再次拼入台账。
            String history = NamespaceFailureMessages.closed(decision.reason(), r.getExecutionError());
            r.setExecutionError(history.substring(0,Math.min(1000,history.length())));
            requests.reviewed(r);
            return null;
        }
        if (!executable(r)) {
            return null;
        }
        r.setExecutionAttempt(r.getExecutionAttempt() + 1);
        r.setStatus("PROVISIONING");
        requests.reviewed(r);
        return r.getExecutionAttempt();
    }

    /** GPU 申请先锁定启用中的集群。非新开申请还需核对原分配和命名空间 UID。 */
    private void confirmGpuForApproval(NamespaceRequest r) {
        if (!hasGpu(r)) {
            return;
        }
        // 审批 GPU 配额前锁住仍启用的集群，再读取审批时可用的 GPU 选项。
        if (requests.lockEnabledCluster(r.getClusterId()) == null) {
            throw new IllegalArgumentException("目标集群不可用");
        }
        GpuRequestOptions options = reviewGpu(r.getId());
        if (!"OPEN".equals(r.getKind())) {
            PlatformTenantNamespace allocation = allocations.selectByPrimaryKey(r.getAllocationId());
            // 继续处理申请前核实原分配仍然生效且租户、集群和空间均未变更。
            if (allocation == null || !Objects.equals(allocation.getTenantId(),r.getTenantId())
                    || !Objects.equals(allocation.getClusterId(),r.getClusterId()) || !Objects.equals(allocation.getNamespace(),r.getNamespace())
                    || !"ACTIVE".equals(allocation.getLifecycle()) || expired(allocation)
                    || allocation.getNamespaceUid() != null && !allocation.getNamespaceUid().equals(options.namespaceUid())) {
                throw new IllegalArgumentException("原空间分配已失效");
            }
        }
        r.setGpuItems(NamespaceGpuRequests.confirm(r.getGpuItems(),options));
        r.setGpuItemsJson(JSON.writeValueAsString(r.getGpuItems()));
    }

    /**
     * 仅在 GPU 配额等待集群确认时返回 true，通知调用方继续轮询。
     * 返回 false 也可能是执行失败或批次已过期，最终状态以申请记录为准。
     */
    private boolean executeAttempt(String id,int attempt,String actor) {
        try {
            // 新建空间的 GPU 申请先单独提交命名空间 UID，后续配额写入失败时仍可核对原空间。
            transaction.executeWithoutResult(tx -> {
                NamespaceRequest r = requests.lock(id);
                // 重新核对执行批次，仅为仍可执行且包含 GPU 配额的新开空间预先确认 UID。
                if (!executable(r) || r.getExecutionAttempt() != attempt || !"OPEN".equals(r.getKind()) || !hasGpu(withQuotaItems(r)) || r.getGpuNamespaceUid() != null) {
                    return;
                }
                // 执行时再次锁定启用中的集群，在创建空间前复查同名分配的归属。
                if (requests.lockEnabledCluster(r.getClusterId()) == null) {
                    throw new IllegalArgumentException("目标集群不可用");
                }
                List<PlatformTenantNamespace> holders =
                        allocations.selectByClusterAndNs(r.getClusterId(),r.getNamespace());
                if (holders.stream().anyMatch(a -> !r.getId().equals(a.getId()) || !r.getTenantId().equals(a.getTenantId()))) {
                    throw new IllegalArgumentException("空间归属已变化");
                }
                // 重试或等待行锁期间可能已到期，在下发创建请求前按当前时间复核。
                requireBeforeDeadline(r, System.currentTimeMillis());
                // 尚未保存 UID 时，按申请标识核实已有空间的归属，空间不存在才创建。
                String uid = lifecycle.ensureRequestedNamespace(r.getClusterId(),r.getNamespace(),r.getId(),r.getGpuNamespaceUid());
                if (uid == null || uid.isBlank() || r.getGpuNamespaceUid() != null && !uid.equals(r.getGpuNamespaceUid())) {
                    throw new IllegalStateException("无法确认本次申请创建的命名空间 UID");
                }
                r.setGpuNamespaceUid(uid);
                requests.reviewed(r);
            });
            // 另起事务重新锁定申请，过期批次不能继续套用已经批准的变更。
            transaction.executeWithoutResult(tx -> {
                NamespaceRequest r = requests.lock(id);
                if (!executable(r) || r.getExecutionAttempt() != attempt) {
                    return;
                }
                // 在当前批次内补齐配额明细并执行审批结果，成功后再标记为已批准。
                applyApproved(withQuotaItems(r));
                r.setStatus("APPROVED");
                r.setExecutor(actor);
                r.setExecutionError(null);
                requests.reviewed(r);
            });
            return false;
        } catch (RuntimeException failure) {
            // 等待集群确认仍按原计划回读，其他失败只记录脱敏后的异常现场。
            if (!(failure instanceof NamespaceGpuRequests.AwaitingConfirmation)) {
                log.warn("命名空间申请执行失败，批次={}", attempt, FailureDiagnostics.diagnostic(failure));
            }
            // 失败后重新锁定申请并比对批次，避免旧执行覆盖新一次重试的状态。
            transaction.executeWithoutResult(tx -> {
                NamespaceRequest r = requests.lock(id);
                if (!executable(r) || r.getExecutionAttempt() != attempt) {
                    return;
                }
                r.setStatus(failure instanceof NamespaceGpuRequests.AwaitingConfirmation ? "PROVISIONING" : "EXEC_FAILED");
                r.setExecutor(actor);
                String message = NamespaceFailureMessages.execution(failure.getMessage(), r.getStatus());
                r.setExecutionError(message.substring(0, Math.min(1000, message.length())));
                requests.reviewed(r);
            });
            return failure instanceof NamespaceGpuRequests.AwaitingConfirmation;
        }
    }

    private void followPending(String id,int attempt,String actor) {
        String token = K8sServerGateway.currentAuthorization();
        if (token == null) {
            return;
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(SecurityContextHolder.getContext().getAuthentication());
        Runnable check = () -> K8sServerGateway.runAs(token,() -> {
            for (int i = 0; i < 12; i++) {
                try { Thread.sleep(5000); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                if (!executeAttempt(id,attempt,actor)) {
                    return;
                }
            }
            transaction.executeWithoutResult(tx -> {
                NamespaceRequest r = requests.lock(id);
                // 人工重试会递增批次号，旧轮询超时后不能把新批次标为失败。
                if (r != null && "PROVISIONING".equals(r.getStatus()) && r.getExecutionAttempt() == attempt) {
                    r.setStatus("EXEC_FAILED");
                    r.setExecutionError("等待集群确认超时，请核对当前额度后重试");
                    requests.reviewed(r);
                }
            });
        });
        Thread.startVirtualThread(new DelegatingSecurityContextRunnable(check,context));
    }

    private boolean executable(NamespaceRequest r) {
        return Set.of("PROVISIONING", "EXEC_FAILED").contains(r.getStatus());
    }

    /** 未设置截止时间的申请不受期限限制，达到截止时间即停止本次审批或执行。 */
    static void requireBeforeDeadline(NamespaceRequest request, long nowMillis) {
        Long expiresAt = request.getExpiresAt();
        if (expiresAt != null && expiresAt <= nowMillis) {
            throw new IllegalArgumentException("申请截止时间已过");
        }
    }

    /** 执行审核通过的申请并处理实际分配结果。 */
    private void applyApproved(NamespaceRequest r) {
        PlatformTenantNamespace row;
        if ("OPEN".equals(r.getKind())) {
            AllocationCreateRequest create = new AllocationCreateRequest();
            create.setTenantId(r.getTenantId());
            create.setNamespace(r.getNamespace());
            create.setClusterId(r.getClusterId());
            create.setExpiresAt(r.getExpiresAt());
            row = hasGpu(r) ? allocationService.createWithGpuQuota(create,r.getId(),r.getGpuNamespaceUid(),uid -> {
                if (!uid.equals(r.getGpuNamespaceUid())) {
                    throw new IllegalStateException("命名空间 UID 已变化");
                }
                gpu.apply(r,uid);
            })
                    : allocationService.createForRequest(create, r.getId());
            r.setClusterId(row.getClusterId());
            r.setAllocationId(row.getId());
        } else {
            row = allocations.lock(r.getAllocationId());
            if (row == null || !Objects.equals(row.getTenantId(), r.getTenantId())) {
                throw new IllegalArgumentException("原空间分配已失效");
            }
        }
        if ("RENEW".equals(r.getKind())) {
            if (r.getExpiresAt() <= System.currentTimeMillis() || row.getExpiresAt() == null || r.getExpiresAt() <= row.getExpiresAt()
                    || !Set.of("ACTIVE","EXPIRED","STOPPED").contains(row.getLifecycle())) {
                throw new IllegalArgumentException("续期目标已变化或正在回收");
            }
            // 仍有效的活动分配直接续期，已过期或停止的分配先进入恢复流程。
            allocations.renew(row.getId(), r.getExpiresAt(), "ACTIVE".equals(row.getLifecycle()) && !expired(row) ? "ACTIVE" : "RESTORING");
        } else if (!quotaItems(r).isEmpty() || hasGpu(r)) {
            if (expired(row) || !"ACTIVE".equals(Objects.requireNonNullElse(row.getLifecycle(), "ACTIVE"))) {
                throw new IllegalArgumentException("分配已到期");
            }
            if (hasGpu(r) && !"OPEN".equals(r.getKind())) {
                if (!Objects.equals(row.getClusterId(),r.getClusterId()) || !Objects.equals(row.getNamespace(),r.getNamespace())) {
                    throw new IllegalArgumentException("GPU 申请的目标分配已变化");
                }
                // 用当前分配的空间 UID 限定 GPU 配额更新目标。
                gpu.apply(r,row.getNamespaceUid());
            }
            if (!quotaItems(r).isEmpty()) {
                applyQuota(r);
            }
        }
    }

    private static boolean hasGpu(NamespaceRequest r) { return r.getGpuItems() != null && !r.getGpuItems().isEmpty(); }

    /** 只在返回视图中转换历史异常，审批和重试继续使用锁定的原始申请。 */
    private NamespaceRequest requestView(NamespaceRequest request) {
        return withQuotaItems(NamespaceFailureMessages.requestView(request));
    }

    private NamespaceRequest withQuotaItems(NamespaceRequest request) {
        if (request.getGpuItemsJson() != null) {
            request.setGpuItems(Arrays.asList(JSON.readValue(request.getGpuItemsJson(),GpuItem[].class)));
        }
        if (request.getQuotaItemsJson() != null) {
            request.setQuotaItems(Arrays.asList(JSON.readValue(request.getQuotaItemsJson(), QuotaItem[].class)));
        }
        return request;
    }

    private static List<QuotaItem> quotaItems(NamespaceRequest request) {
        if (request.getQuotaItems() != null) {
            return request.getQuotaItems();
        }
        if (request.getQuotaKey() == null) {
            return List.of();
        }
        return List.of(new QuotaItem(request.getQuotaKey(), request.getBaseline(),
                request.getTargetValue(), request.getApprovedValue()));
    }

    static void approveQuotaItems(NamespaceRequest request) {
        List<QuotaItem> approved = quotaItems(request).stream().map(item ->
                new QuotaItem(item.key(), item.baseline(), item.targetValue(), item.targetValue())).toList();
        if (request.getQuotaItems() != null) {
            request.setQuotaItems(approved);
            request.setQuotaItemsJson(JSON.writeValueAsString(approved));
        } else if (!approved.isEmpty()) {
            request.setApprovedValue(approved.getFirst().approvedValue());
        }
    }

    private static void validateAmount(String key, BigDecimal value) {
        if (value == null || value.signum() <= 0 || value.precision() - value.scale() > 18
                || value.stripTrailingZeros().scale() > (key.endsWith("Cpu") ? 3 : 0)) {
            throw new IllegalArgumentException("配额必须为正数，并符合该资源的单位：" + key);
        }
        if (("pods".equals(key) || "persistentVolumeClaims".equals(key))
                && value.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("数量配额超出范围：" + key);
        }
    }

    /** 按审批结果提交配额变更。 */
    void applyQuota(NamespaceRequest r) {
        List<QuotaItem> items = quotaItems(r);
        ResourceQuotaDTO quota = namespaces.quotaGet(r.getClusterId(), r.getNamespace());
        if (quota == null) {
            quota = new ResourceQuotaDTO();
        }
        if (Boolean.TRUE.equals(quota.getMultiple())) {
            throw new IllegalArgumentException("空间有多份配额，请核对其他约束");
        }
        BeanWrapperImpl fields = new BeanWrapperImpl(quota);
        List<QuotaItem> changed = items.stream()
                .filter(item -> !matchesAmount(fields.getPropertyValue(item.key()), item.approvedValue())).toList();
        if (changed.isEmpty()) {
            if (hasGpu(r)) {
                verifyObservedQuota(quota,items);
            }
            return;
        }
        for (QuotaItem item : changed) {
            if (!matchesAmount(fields.getPropertyValue(item.key()), item.baseline())) {
                throw new IllegalArgumentException("当前上限已变化，请重新核对：" + item.key());
            }
        }
        changed.forEach(item -> fields.setPropertyValue(item.key(), item.approvedValue()));
        NamespaceQuotaUpsertRequest update = new NamespaceQuotaUpsertRequest();
        update.setClusterId(r.getClusterId());
        update.setNamespace(r.getNamespace());
        update.setQuota(quota);
        namespaces.quotaUpsert(update);
        ResourceQuotaDTO saved = namespaces.quotaGet(r.getClusterId(), r.getNamespace());
        if (saved == null || Boolean.TRUE.equals(saved.getMultiple())) {
            throw new IllegalStateException("配额尚未生效或存在其他配额约束");
        }
        if (hasGpu(r)) {
            verifyObservedQuota(saved,items);
        }
        BeanWrapperImpl actual = new BeanWrapperImpl(saved);
        for (QuotaItem item : items) {
            if (!matchesAmount(actual.getPropertyValue(item.key()), item.approvedValue())) {
                throw new IllegalStateException("配额尚未生效：" + item.key());
            }
        }
    }

    private static void verifyObservedQuota(ResourceQuotaDTO quota,List<QuotaItem> items) {
        ResourceQuotaUsedDTO hard = quota.getObservedHard();
        if (hard == null) {
            throw new NamespaceGpuRequests.AwaitingConfirmation("等待 Kubernetes 确认常规配额");
        }
        BeanWrapperImpl values = new BeanWrapperImpl(hard);
        for (QuotaItem item : items) {
            if (!matchesAmount(values.getPropertyValue(item.key()),item.approvedValue())) {
                throw new NamespaceGpuRequests.AwaitingConfirmation("常规配额尚未生效：" + item.key());
            }
        }
    }

    private static boolean matchesAmount(Object actual, BigDecimal expected) {
        if (actual == null || expected == null) {
            return actual == null && expected == null;
        }
        return new BigDecimal(actual.toString()).compareTo(expected) == 0;
    }

    private static boolean expired(PlatformTenantNamespace row) {
        return row.getExpiresAt() != null && row.getExpiresAt() <= System.currentTimeMillis();
    }
    private void requireAdmin() {
        if (!auth.isPlatformSide()) {
            throw new IllegalArgumentException("需要平台管理员权限");
        }
    }

    /** 查询回收队列中的分配记录。 */
    public List<NamespaceRequestMapper.RecoveryRow> recoveryQueue() {
        requireAdmin();
        // 回收队列同时包含分配失败记录，沿用分配列表的展示口径。
        return requests.recoveryQueue().stream().map(NamespaceFailureMessages::recoveryView).toList();
    }

    /** 预览命名空间回收影响。 */
    public NamespaceRecoveryPreview preview(Recovery request) {
        requireAdmin();
        PlatformTenantNamespace row = allocations.selectByPrimaryKey(request.allocationId());
        if (auth.hatTenantId() != null) {
            throw new IllegalArgumentException("请切换到平台视图操作");
        }
        if (row == null || row.getLifecycle() == null || !Set.of("ACTIVE","EXPIRED","STOPPED","ALLOCATION_FAILED").contains(row.getLifecycle())) {
            throw new IllegalArgumentException("该分配不存在或正在处理，请刷新后重试");
        }
        if (Set.of("default","platform-system").contains(row.getNamespace())) {
            throw new IllegalArgumentException("系统空间受保护");
        }
        if (allocations.selectByClusterAndNs(row.getClusterId(), row.getNamespace()).stream()
                .anyMatch(other -> !row.getId().equals(other.getId()))) {
            throw new IllegalArgumentException("空间还有其他分配，需先核对归属");
        }
        // 先排除不可由租户申请或回收的受保护空间。
        namespaces.assertTenantNamespaceName(row.getNamespace());
        // 预览前还需核对目标集群、命名空间是否存在并允许修改。
        namespaces.requireEditable(row.getClusterId(), row.getNamespace());
        // 读取集群中的影响清单，并用实时 UID 与分配记录核对空间身份。
        NamespaceRecoveryPreview preview = lifecycle.recoveryPreview(row.getClusterId(), row.getNamespace());
        if (row.getNamespaceUid() == null || row.getNamespaceUid().isBlank()) {
            throw new IllegalArgumentException("历史分配缺少空间 UID，请先核实归属并补齐 UID");
        }
        if (!row.getNamespaceUid().equals(preview.uid())) {
            throw new IllegalArgumentException("空间 UID 已改变");
        }
        // 将平台侧的资源影响按类别汇总，和执行面返回的工作负载及卷清单一起展示。
        LinkedHashMap<String, List<String>> resources = allocations.impact(row).stream().collect(Collectors.groupingBy(
                PlatformTenantNamespaceMapper.Impact::category, LinkedHashMap::new,
                Collectors.mapping(PlatformTenantNamespaceMapper.Impact::detail, Collectors.toList())));
        return new NamespaceRecoveryPreview(preview.uid(), preview.pods(), preview.volumes(), preview.workloads(),
                preview.endpoints(), preview.ownershipWarnings(), resources);
    }

    /** 重试空间回收或恢复任务，按分配记录的生命周期校验，与申请审批的执行批次独立。 */
    public void retry(Recovery request) {
        requireAdmin();
        if (auth.hatTenantId() != null) {
            throw new IllegalArgumentException("请切换到平台视图操作");
        }
        PlatformTenantNamespace row = allocations.selectByPrimaryKey(request.allocationId());
        // 重试请求须与当前生命周期一致，防止已完成或已切换阶段的任务被重复推进。
        if (row == null || row.getLifecycle() == null || !row.getLifecycle().equals(request.lifecycle())
                || !(Set.of("STOPPING","RESTORING","DELETING").contains(row.getLifecycle())
                     || ("ACTIVE".equals(row.getLifecycle()) && expired(row)))) {
            throw new IllegalArgumentException("该任务已完成或状态变化，请刷新");
        }
        // 即使重试参数与台账一致，也要排除不允许由租户使用的空间名称。
        namespaces.assertTenantNamespaceName(row.getNamespace());
        // 按已核对的分配 ID 和当前生命周期重试，沿用原任务所处的阶段。
        lifecycle.retryRecovery(row.getId(),row.getLifecycle());
    }

    /** 恢复已停用的命名空间。 */
    @Transactional
    public void restore(Recovery request) {
        requireAdmin();
        PlatformTenantNamespace row = allocations.lock(request.allocationId());
        if (row == null || !"STOPPED".equals(row.getLifecycle()) || expired(row)) {
            throw new IllegalArgumentException("仅可恢复仍在有效期内且已停止的空间");
        }
        // 在持锁期间重读影响范围，核对用户预览时的 UID 以排除同名重建。
        NamespaceRecoveryPreview impact = preview(request);
        if (!impact.uid().equals(request.uid())) {
            throw new IllegalArgumentException("请重新预览空间");
        }
        allocations.transition(row.getId(), "RESTORING", null);
    }

    /** 发起命名空间回收。 */
    @Transactional
    public void reclaim(Recovery request, boolean delete) {
        requireAdmin();
        PlatformTenantNamespace row = allocations.lock(request.allocationId());
        if (row == null) {
            throw new IllegalArgumentException("分配不存在");
        }
        NamespaceRecoveryPreview preview = preview(request);
        if (!delete && "ALLOCATION_FAILED".equals(row.getLifecycle())) {
            throw new IllegalArgumentException("分配未完成，请重试分配或确认删除");
        }
        if (delete) {
            // 页面打开后可能已续期或恢复。确认只适用于当时看到的这一次分配。
            if (!Objects.equals(request.lifecycle(), row.getLifecycle())
                    || !Objects.equals(request.expiresAt(), row.getExpiresAt())) {
                throw new IllegalArgumentException("空间状态或有效期已变化，请刷新后重新确认删除");
            }
            List<String> blockers = preview.resources().get("BLOCK");
            if (blockers != null && !blockers.isEmpty()) {
                throw new IllegalArgumentException("暂时无法删除：" + String.join("、", blockers));
            }
        }
        boolean manual = "ACTIVE".equals(row.getLifecycle());
        if (!preview.uid().equals(request.uid()) || ((delete || manual) && !row.getNamespace().equals(request.confirmation()))) {
            throw new IllegalArgumentException("请重新预览并确认空间");
        }
        if (!delete && "STOPPED".equals(row.getLifecycle())) {
            return;
        }
        allocations.transition(row.getId(), delete ? "DELETING" : "STOPPING", null);
    }
}

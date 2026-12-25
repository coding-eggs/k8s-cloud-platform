package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.security.concurrent.DelegatingSecurityContextRunnable;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
import com.coding.common.models.k8s.dto.ResourceQuotaUsedDTO;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.security.AuthContext;
import com.coding.common.utils.K8sNaming;
import com.coding.data.mapper.auth.*;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.NamespaceRequest.QuotaItem;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.AllocationCreateRequest;
import com.coding.platformapi.models.NamespaceQuotaUpsertRequest;
import lombok.RequiredArgsConstructor;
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
import java.util.UUID;
import java.util.stream.Collectors;

import java.util.Objects;
import java.util.Set;

/** 处理命名空间申请、审核、扩容和回收，关联租户与实际分配记录。 */
@Service
@RequiredArgsConstructor
public class NamespaceRequestService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> QUOTAS = Set.of("requestsCpu","limitsCpu","requestsMemory","limitsMemory","pods","persistentVolumeClaims");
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
     * 校验申请人和目标范围，重新提交时还要核对原申请的归属与状态。
     *
     * @param r 待提交的命名空间申请
     */
    @Transactional
    public void submit(NamespaceRequest r) {
        String tenant = auth.hatTenantId();
        if (tenant == null || r.getId() == null || !r.getId().matches("[a-zA-Z0-9-]{16,64}")
                || r.getPurpose() == null || r.getPurpose().isBlank() || r.getPurpose().length() > 1000) {
            throw new IllegalArgumentException("需要租户身份、提交标识及申请原因");
        }
        r.setTenantId(tenant);
        r.setApplicant(auth.current().getUsername());
        r.setId(UUID.nameUUIDFromBytes((tenant + "|" + r.getApplicant() + "|" + r.getId())
                .getBytes(StandardCharsets.UTF_8)).toString());
        if (requests.submitted(r.getId()) != null) {
            return;
        }
        if (r.getSourceRequestId() != null) {
            NamespaceRequest source = requests.lock(r.getSourceRequestId());
            // 重新提交只接受本人在同一租户下符合关闭或驳回条件的原申请。
            if (source == null || !tenant.equals(source.getTenantId()) || !r.getApplicant().equals(source.getApplicant())
                    || !Set.of("REJECTED","EXEC_CLOSED").contains(source.getStatus()) || !Objects.equals(r.getKind(), source.getKind())) {
                throw new IllegalArgumentException("只能根据本人已驳回的申请重新提交");
            }
        }
        r.setPreviousExpiresAt(null);
        if (r.getKind() == null || !Set.of("OPEN","EXPAND","RENEW").contains(r.getKind())) {
            throw new IllegalArgumentException("申请类型无效");
        }
        if ("OPEN".equals(r.getKind())) {
            K8sNaming.validateRawName(r.getNamespace(), "", "namespace");
            if (r.getClusterId() == null || requests.clusterChoices().stream().noneMatch(c -> c.clusterId().equals(r.getClusterId()))) {
                throw new IllegalArgumentException("请选择已启用的目标集群");
            }
            namespaces.assertTenantNamespaceName(r.getNamespace());
            if (!lifecycle.namespaceNameAvailable(r.getClusterId(), r.getNamespace())) {
                throw new IllegalArgumentException("该命名空间名称已占用");
            }
            if (requests.lockEnabledCluster(r.getClusterId()) == null) {
                throw new IllegalArgumentException("目标集群不可用");
            }
            String pendingId = requests.openInProgress(r.getClusterId(), r.getNamespace());
            if (r.getId().equals(pendingId)) {
                return;
            }
            if (!allocations.selectByClusterAndNs(r.getClusterId(), r.getNamespace()).isEmpty()
                    || pendingId != null) {
                throw new IllegalArgumentException("该名称已有分配或开通申请，请查看申请记录或更换名称");
            }
            r.setAllocationId(null);
        } else {
            PlatformTenantNamespace allocation = allocations.selectByPrimaryKey(r.getAllocationId());
            if (allocation == null || !tenant.equals(allocation.getTenantId())) {
                throw new IllegalArgumentException("空间分配不存在");
            }
            r.setPreviousExpiresAt(allocation.getExpiresAt());
            r.setNamespace(allocation.getNamespace());
            r.setClusterId(allocation.getClusterId());
            if ("RENEW".equals(r.getKind()) && (allocation.getExpiresAt() == null || r.getExpiresAt() == null ||
                    r.getExpiresAt() <= allocation.getExpiresAt())) {
                throw new IllegalArgumentException("请选择更晚的续期日期");
            }
            if ("EXPAND".equals(r.getKind()) && (!"ACTIVE".equals(allocation.getLifecycle()) || expired(allocation))) {
                throw new IllegalArgumentException("分配已到期或正在回收");
            }
        }
        if (r.getExpiresAt() != null && r.getExpiresAt() <= System.currentTimeMillis()) {
            throw new IllegalArgumentException("申请期限已过");
        }
        List<QuotaItem> items = r.getQuotaItems();
        if (items != null && r.getQuotaKey() != null) {
            throw new IllegalArgumentException("配额请使用同一种提交格式");
        }
        List<QuotaItem> requested = quotaItems(r);
        boolean expand = "EXPAND".equals(r.getKind());
        r.setGpuItemsJson(null);
        boolean wantsGpu = r.getGpuItems() != null && !r.getGpuItems().isEmpty();
        if (wantsGpu) {
            if ("RENEW".equals(r.getKind())) {
                throw new IllegalArgumentException("续期申请不能修改 GPU 配额");
            }
            GpuRequestOptions options = gpuOptions(new GpuScope(r.getClusterId(),r.getAllocationId()));
            r.setGpuItems(NamespaceGpuRequests.snapshot(r.getGpuItems(),options));
            r.setGpuItemsJson(JSON.writeValueAsString(r.getGpuItems()));
        }
        if ((expand && requested.isEmpty() && !wantsGpu) || ("RENEW".equals(r.getKind()) && !requested.isEmpty())) {
            throw new IllegalArgumentException("申请类型与配额内容不符");
        }
        HashSet<String> keys = new HashSet<String>();
        for (QuotaItem item : requested) {
            if (item == null || item.key() == null || !QUOTAS.contains(item.key()) || !keys.add(item.key())) {
                throw new IllegalArgumentException("配额项无效或重复");
            }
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
            r.setQuotaItemsJson(JSON.writeValueAsString(items.stream()
                    .map(item -> new QuotaItem(item.key(), item.baseline(), item.targetValue(), null)).toList()));
        }
        try { requests.insert(r); }
        catch (DuplicateKeyException e) {
            NamespaceRequest existing = requests.lock(r.getId());
            if (existing == null || !tenant.equals(existing.getTenantId()) || !r.getApplicant().equals(existing.getApplicant())) {
                throw e;
            }
        }
    }

    /** 查询我提交的命名空间申请。 */
    public List<NamespaceRequest> mine() {
        return requests.mine(auth.hatTenantId(), auth.current().getUsername()).stream().map(this::withQuotaItems).toList();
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
                row.getExpiresAt() - now <= 86_400_000L ? 1 : 7, recipient) == 1).toList();
    }

    /**
     * 列出命名空间申请。
     *
     * @param tenantId 租户标识
     */
    public List<NamespaceRequest> list(String tenantId) {
        requireAdmin();
        return requests.list(tenantId).stream().map(this::withQuotaItems).toList();
    }

    /** 查询等待审核的申请。 */
    public List<NamespaceRequest> reviewQueue(boolean pendingOnly) {
        requireAdmin();
        return requests.reviewQueue(pendingOnly).stream().map(this::withQuotaItems).toList();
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
        return withQuotaItems(r);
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
                if (!decision.approve()) {
                    if (!"EXEC_FAILED".equals(r.getStatus()) || !hasGpu(withQuotaItems(r))) {
                        return null;
                    }
                    if (decision.reason() == null || decision.reason().isBlank() || decision.reason().length() > 500) {
                        throw new IllegalArgumentException("请填写 500 字以内的结束原因");
                    }
                    r.setStatus("EXEC_CLOSED");
                    r.setExecutor(actor);
                    String history = "结束执行：" + decision.reason() + "；上次执行：" + Objects.toString(r.getExecutionError(),"");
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
                if (r.getExpiresAt() != null && r.getExpiresAt() <= System.currentTimeMillis()) {
                    throw new IllegalArgumentException("申请截止时间已过");
                }
                withQuotaItems(r);
                if (hasGpu(r)) {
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
        if (attempt != null && executeAttempt(decision.id(),attempt,actor)) {
            followPending(decision.id(),attempt,actor);
        }
        return transaction.execute(tx -> withQuotaItems(requests.lock(decision.id())));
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
                if (!executable(r) || r.getExecutionAttempt() != attempt || !"OPEN".equals(r.getKind()) || !hasGpu(withQuotaItems(r)) || r.getGpuNamespaceUid() != null) {
                    return;
                }
                if (requests.lockEnabledCluster(r.getClusterId()) == null) {
                    throw new IllegalArgumentException("目标集群不可用");
                }
                List<PlatformTenantNamespace> holders =
                        allocations.selectByClusterAndNs(r.getClusterId(),r.getNamespace());
                if (holders.stream().anyMatch(a -> !r.getId().equals(a.getId()) || !r.getTenantId().equals(a.getTenantId()))) {
                    throw new IllegalArgumentException("空间归属已变化");
                }
                String uid = lifecycle.ensureRequestedNamespace(r.getClusterId(),r.getNamespace(),r.getId(),r.getGpuNamespaceUid());
                if (uid == null || uid.isBlank() || r.getGpuNamespaceUid() != null && !uid.equals(r.getGpuNamespaceUid())) {
                    throw new IllegalStateException("无法确认本次申请创建的命名空间 UID");
                }
                r.setGpuNamespaceUid(uid);
                requests.reviewed(r);
            });
            transaction.executeWithoutResult(tx -> {
                NamespaceRequest r = requests.lock(id);
                if (!executable(r) || r.getExecutionAttempt() != attempt) {
                    return;
                }
                applyApproved(withQuotaItems(r));
                r.setStatus("APPROVED");
                r.setExecutor(actor);
                r.setExecutionError(null);
                requests.reviewed(r);
            });
            return false;
        } catch (RuntimeException failure) {
            transaction.executeWithoutResult(tx -> {
                NamespaceRequest r = requests.lock(id);
                if (!executable(r) || r.getExecutionAttempt() != attempt) {
                    return;
                }
                r.setStatus(failure instanceof NamespaceGpuRequests.AwaitingConfirmation ? "PROVISIONING" : "EXEC_FAILED");
                r.setExecutor(actor);
                String message = Objects.toString(failure.getMessage(), "执行失败");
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
            allocations.renew(row.getId(), r.getExpiresAt(), "ACTIVE".equals(row.getLifecycle()) && !expired(row) ? "ACTIVE" : "RESTORING");
        } else if (!quotaItems(r).isEmpty() || hasGpu(r)) {
            if (expired(row) || !"ACTIVE".equals(Objects.requireNonNullElse(row.getLifecycle(), "ACTIVE"))) {
                throw new IllegalArgumentException("分配已到期");
            }
            if (hasGpu(r) && !"OPEN".equals(r.getKind())) {
                if (!Objects.equals(row.getClusterId(),r.getClusterId()) || !Objects.equals(row.getNamespace(),r.getNamespace())) {
                    throw new IllegalArgumentException("GPU 申请的目标分配已变化");
                }
                gpu.apply(r,row.getNamespaceUid());
            }
            if (!quotaItems(r).isEmpty()) {
                applyQuota(r);
            }
        }
    }

    private static boolean hasGpu(NamespaceRequest r) { return r.getGpuItems() != null && !r.getGpuItems().isEmpty(); }

    private NamespaceRequest withQuotaItems(NamespaceRequest request) {
        if (request.getGpuItemsJson() != null) {
            request.setGpuItems(Arrays.asList(JSON.readValue(request.getGpuItemsJson(),NamespaceRequest.GpuItem[].class)));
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
        return requests.recoveryQueue();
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
        namespaces.assertTenantNamespaceName(row.getNamespace());
        namespaces.requireEditable(row.getClusterId(), row.getNamespace());
        NamespaceRecoveryPreview preview = lifecycle.recoveryPreview(row.getClusterId(), row.getNamespace());
        if (row.getNamespaceUid() == null || row.getNamespaceUid().isBlank()) {
            throw new IllegalArgumentException("历史分配缺少空间 UID，请先核实归属并补齐 UID");
        }
        if (!row.getNamespaceUid().equals(preview.uid())) {
            throw new IllegalArgumentException("空间 UID 已改变");
        }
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
        namespaces.assertTenantNamespaceName(row.getNamespace());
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

package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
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

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import java.util.Objects;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class NamespaceRequestService {
    private static final tools.jackson.databind.json.JsonMapper JSON = tools.jackson.databind.json.JsonMapper.builder().build();
    private static final Set<String> QUOTAS = Set.of("requestsCpu","limitsCpu","requestsMemory","limitsMemory","pods","persistentVolumeClaims");
    private final AuthContext auth;
    private final NamespaceRequestMapper requests;
    private final PlatformTenantNamespaceMapper allocations;
    private final NamespaceAllocationService allocationService;
    private final NamespaceService namespaces;
    private final K8sLifecycleClient lifecycle;
    private final TransactionTemplate transaction;

    public record Review(String id, boolean approve, String reason, boolean retry) {}

    public List<NamespaceRequestMapper.ClusterChoice> clusterChoices() {
        if (auth.hatTenantId() == null) throw new IllegalArgumentException("需要租户身份");
        return requests.clusterChoices();
    }
    public record Recovery(String allocationId, String uid, String confirmation) {}

    @Transactional
    public void submit(NamespaceRequest r) {
        String tenant = auth.hatTenantId();
        if (tenant == null || r.getId() == null || !r.getId().matches("[a-zA-Z0-9-]{16,64}")
                || r.getPurpose() == null || r.getPurpose().isBlank() || r.getPurpose().length() > 1000)
            throw new IllegalArgumentException("需要租户身份、提交标识及申请原因");
        r.setTenantId(tenant);
        r.setApplicant(auth.current().getUsername());
        r.setId(java.util.UUID.nameUUIDFromBytes((tenant + "|" + r.getApplicant() + "|" + r.getId())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        if (requests.submitted(r.getId()) != null) return;
        if (r.getSourceRequestId() != null) {
            var source = requests.lock(r.getSourceRequestId());
            if (source == null || !tenant.equals(source.getTenantId()) || !r.getApplicant().equals(source.getApplicant())
                    || !"REJECTED".equals(source.getStatus()) || !Objects.equals(r.getKind(), source.getKind()))
                throw new IllegalArgumentException("只能根据本人已驳回的申请重新提交");
        }
        r.setPreviousExpiresAt(null);
        if (r.getKind() == null || !Set.of("OPEN","EXPAND","RENEW").contains(r.getKind())) throw new IllegalArgumentException("申请类型无效");
        if ("OPEN".equals(r.getKind())) {
            K8sNaming.validateRawName(r.getNamespace(), "", "namespace");
            if (r.getClusterId() == null || requests.clusterChoices().stream().noneMatch(c -> c.clusterId().equals(r.getClusterId())))
                throw new IllegalArgumentException("请选择已启用的目标集群");
            namespaces.assertTenantNamespaceName(r.getNamespace());
            if (!lifecycle.namespaceNameAvailable(r.getClusterId(), r.getNamespace()))
                throw new IllegalArgumentException("该命名空间名称已占用");
            if (requests.lockEnabledCluster(r.getClusterId()) == null) throw new IllegalArgumentException("目标集群不可用");
            String pendingId = requests.openInProgress(r.getClusterId(), r.getNamespace());
            if (r.getId().equals(pendingId)) return;
            if (!allocations.selectByClusterAndNs(r.getClusterId(), r.getNamespace()).isEmpty()
                    || pendingId != null)
                throw new IllegalArgumentException("该名称已有分配或开通申请，请查看申请记录或更换名称");
            r.setAllocationId(null);
        } else {
            var allocation = allocations.selectByPrimaryKey(r.getAllocationId());
            if (allocation == null || !tenant.equals(allocation.getTenantId())) throw new IllegalArgumentException("空间分配不存在");
            r.setPreviousExpiresAt(allocation.getExpiresAt());
            r.setNamespace(allocation.getNamespace());
            r.setClusterId(allocation.getClusterId());
            if ("RENEW".equals(r.getKind()) && (allocation.getExpiresAt() == null || r.getExpiresAt() == null ||
                    r.getExpiresAt() <= allocation.getExpiresAt())) throw new IllegalArgumentException("请选择更晚的续期日期");
            if ("EXPAND".equals(r.getKind()) && (!"ACTIVE".equals(allocation.getLifecycle()) || expired(allocation)))
                throw new IllegalArgumentException("分配已到期或正在回收");
        }
        if (r.getExpiresAt() != null && r.getExpiresAt() <= System.currentTimeMillis()) throw new IllegalArgumentException("申请期限已过");
        var items = r.getQuotaItems();
        if (items != null && r.getQuotaKey() != null)
            throw new IllegalArgumentException("配额请使用同一种提交格式");
        var requested = quotaItems(r);
        boolean expand = "EXPAND".equals(r.getKind());
        if ((expand && requested.isEmpty()) || ("RENEW".equals(r.getKind()) && !requested.isEmpty()))
            throw new IllegalArgumentException("申请类型与配额内容不符");
        var keys = new HashSet<String>();
        for (var item : requested) {
            if (item == null || item.key() == null || !QUOTAS.contains(item.key()) || !keys.add(item.key()))
                throw new IllegalArgumentException("配额项无效或重复");
            validateAmount(item.key(), item.targetValue());
            if (expand && (item.baseline() == null || item.baseline().signum() < 0
                    || item.targetValue().compareTo(item.baseline()) <= 0))
                throw new IllegalArgumentException("扩容目标必须高于当前上限");
            if (!expand && item.baseline() != null)
                throw new IllegalArgumentException("开通申请无需填写原配额");
        }
        if (items != null) {
            r.setQuotaItemsJson(JSON.writeValueAsString(items.stream()
                    .map(item -> new QuotaItem(item.key(), item.baseline(), item.targetValue(), null)).toList()));
        }
        try { requests.insert(r); }
        catch (DuplicateKeyException e) {
            var existing = requests.lock(r.getId());
            if (existing == null || !tenant.equals(existing.getTenantId()) || !r.getApplicant().equals(existing.getApplicant())) throw e;
        }
    }

    public List<NamespaceRequest> mine() {
        return requests.mine(auth.hatTenantId(), auth.current().getUsername()).stream().map(this::withQuotaItems).toList();
    }

    @Transactional
    public List<PlatformTenantNamespace> reminders() {
        String tenant = auth.hatTenantId();
        if (tenant == null) requireAdmin();
        String recipient = auth.current().getUsername();
        long now = System.currentTimeMillis();
        return requests.soon(tenant).stream().filter(row -> requests.deliver(row.getId(),row.getExpiresAt(),
                row.getExpiresAt() - now <= 86_400_000L ? 1 : 7, recipient) == 1).toList();
    }

    public List<NamespaceRequest> list(String tenantId) {
        requireAdmin();
        return requests.list(tenantId).stream().map(this::withQuotaItems).toList();
    }

    public List<NamespaceRequest> reviewQueue(boolean pendingOnly) {
        requireAdmin();
        return requests.reviewQueue(pendingOnly).stream().map(this::withQuotaItems).toList();
    }

    @Transactional
    public NamespaceRequest withdraw(String id) {
        var r = requests.lock(id);
        String tenant = auth.hatTenantId();
        if (r == null || tenant == null || !tenant.equals(r.getTenantId()) || !auth.current().getUsername().equals(r.getApplicant()))
            throw new IllegalArgumentException("申请不存在");
        if ("PENDING".equals(r.getStatus())) {
            r.setStatus("WITHDRAWN");
            requests.reviewed(r);
        }
        return withQuotaItems(r);
    }

    public NamespaceRequest review(Review decision) {
        requireAdmin();
        String actor = auth.current().getUsername();
        Integer attempt = transaction.execute(tx -> {
            var r = requests.lock(decision.id());
            if (r == null) throw new IllegalArgumentException("申请不存在");
            if (decision.retry()) {
                if (!decision.approve() || !executable(r)) return null;
                r.setExecutionAttempt(r.getExecutionAttempt() + 1);
                r.setStatus("PROVISIONING");
                requests.reviewed(r);
                return r.getExecutionAttempt();
            }
            if (!"PENDING".equals(r.getStatus())) return null;
            if (!decision.approve() && (decision.reason() == null || decision.reason().isBlank()))
                throw new IllegalArgumentException("请填写驳回原因");
            if (decision.reason() != null && decision.reason().length() > 1000)
                throw new IllegalArgumentException("审批意见不能超过 1000 字");
            if (decision.approve()) {
                if ("OPEN".equals(r.getKind()) && (r.getClusterId() == null || r.getClusterId().isBlank()))
                    throw new IllegalArgumentException("旧申请缺少目标集群，请驳回后由申请人重新提交");
                if (r.getExpiresAt() != null && r.getExpiresAt() <= System.currentTimeMillis())
                    throw new IllegalArgumentException("申请截止时间已过");
                approveQuotaItems(withQuotaItems(r));
            }
            r.setExecutionAttempt(decision.approve() ? 1 : 0);
            r.setReviewedAt(new java.util.Date());
            r.setReviewer(actor);
            r.setReason(decision.reason());
            r.setStatus(decision.approve() ? "PROVISIONING" : "REJECTED");
            requests.reviewed(r);
            return decision.approve() ? r.getExecutionAttempt() : null;
        });
        if (attempt != null) {
            try {
                transaction.executeWithoutResult(tx -> {
                    var r = requests.lock(decision.id());
                    if (!executable(r) || r.getExecutionAttempt() != attempt) return;
                    applyApproved(withQuotaItems(r));
                    r.setStatus("APPROVED");
                    r.setExecutor(actor);
                    r.setExecutionError(null);
                    requests.reviewed(r);
                });
            } catch (RuntimeException failure) {
                transaction.executeWithoutResult(tx -> {
                    var r = requests.lock(decision.id());
                    if (!executable(r) || r.getExecutionAttempt() != attempt) return;
                    r.setStatus("EXEC_FAILED");
                    r.setExecutor(actor);
                    String message = Objects.toString(failure.getMessage(), "执行失败");
                    r.setExecutionError(message.substring(0, Math.min(1000, message.length())));
                    requests.reviewed(r);
                });
            }
        }
        return transaction.execute(tx -> withQuotaItems(requests.lock(decision.id())));
    }

    private boolean executable(NamespaceRequest r) {
        return Set.of("PROVISIONING", "EXEC_FAILED").contains(r.getStatus());
    }

    private void applyApproved(NamespaceRequest r) {
        PlatformTenantNamespace row;
        if ("OPEN".equals(r.getKind())) {
            var create = new AllocationCreateRequest();
            create.setTenantId(r.getTenantId());
            create.setNamespace(r.getNamespace());
            create.setClusterId(r.getClusterId());
            create.setExpiresAt(r.getExpiresAt());
            row = allocationService.createForRequest(create, r.getId());
            r.setClusterId(row.getClusterId());
            r.setAllocationId(row.getId());
        } else {
            row = allocations.lock(r.getAllocationId());
            if (row == null || !Objects.equals(row.getTenantId(), r.getTenantId())) throw new IllegalArgumentException("原空间分配已失效");
        }
        if ("RENEW".equals(r.getKind())) {
            if (r.getExpiresAt() <= System.currentTimeMillis() || row.getExpiresAt() == null || r.getExpiresAt() <= row.getExpiresAt()
                    || !Set.of("ACTIVE","EXPIRED","STOPPED").contains(row.getLifecycle()))
                throw new IllegalArgumentException("续期目标已变化或正在回收");
            allocations.renew(row.getId(), r.getExpiresAt(), "ACTIVE".equals(row.getLifecycle()) && !expired(row) ? "ACTIVE" : "RESTORING");
        } else if (!quotaItems(r).isEmpty()) {
            if (expired(row) || !"ACTIVE".equals(Objects.requireNonNullElse(row.getLifecycle(), "ACTIVE"))) throw new IllegalArgumentException("分配已到期");
            applyQuota(r);
        }
    }

    private NamespaceRequest withQuotaItems(NamespaceRequest request) {
        if (request.getQuotaItemsJson() != null)
            request.setQuotaItems(Arrays.asList(JSON.readValue(request.getQuotaItemsJson(), QuotaItem[].class)));
        return request;
    }

    private static List<QuotaItem> quotaItems(NamespaceRequest request) {
        if (request.getQuotaItems() != null) return request.getQuotaItems();
        if (request.getQuotaKey() == null) return List.of();
        return List.of(new QuotaItem(request.getQuotaKey(), request.getBaseline(),
                request.getTargetValue(), request.getApprovedValue()));
    }

    static void approveQuotaItems(NamespaceRequest request) {
        var approved = quotaItems(request).stream().map(item ->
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
                || value.stripTrailingZeros().scale() > (key.endsWith("Cpu") ? 3 : 0))
            throw new IllegalArgumentException("配额必须为正数，并符合该资源的单位：" + key);
        if (("pods".equals(key) || "persistentVolumeClaims".equals(key))
                && value.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0)
            throw new IllegalArgumentException("数量配额超出范围：" + key);
    }

    void applyQuota(NamespaceRequest r) {
        var items = quotaItems(r);
        ResourceQuotaDTO quota = namespaces.quotaGet(r.getClusterId(), r.getNamespace());
        if (quota == null) quota = new ResourceQuotaDTO();
        if (Boolean.TRUE.equals(quota.getMultiple())) throw new IllegalArgumentException("空间有多份配额，请核对其他约束");
        var fields = new BeanWrapperImpl(quota);
        var changed = items.stream()
                .filter(item -> !matchesAmount(fields.getPropertyValue(item.key()), item.approvedValue())).toList();
        if (changed.isEmpty()) return;
        for (var item : changed) {
            if (!matchesAmount(fields.getPropertyValue(item.key()), item.baseline()))
                throw new IllegalArgumentException("当前上限已变化，请重新核对：" + item.key());
        }
        changed.forEach(item -> fields.setPropertyValue(item.key(), item.approvedValue()));
        var update = new NamespaceQuotaUpsertRequest();
        update.setClusterId(r.getClusterId());
        update.setNamespace(r.getNamespace());
        update.setQuota(quota);
        namespaces.quotaUpsert(update);
        var saved = namespaces.quotaGet(r.getClusterId(), r.getNamespace());
        if (saved == null) throw new IllegalStateException("配额尚未生效");
        var actual = new BeanWrapperImpl(saved);
        for (var item : items) {
            if (!matchesAmount(actual.getPropertyValue(item.key()), item.approvedValue()))
                throw new IllegalStateException("配额尚未生效：" + item.key());
        }
    }

    private static boolean matchesAmount(Object actual, BigDecimal expected) {
        if (actual == null || expected == null) return actual == null && expected == null;
        return new BigDecimal(actual.toString()).compareTo(expected) == 0;
    }

    private static boolean expired(PlatformTenantNamespace row) {
        return row.getExpiresAt() != null && row.getExpiresAt() <= System.currentTimeMillis();
    }
    private void requireAdmin() {
        if (!auth.isPlatformSide()) throw new IllegalArgumentException("需要平台管理员权限");
    }

    public List<NamespaceRequestMapper.RecoveryRow> recoveryQueue() {
        requireAdmin();
        return requests.recoveryQueue();
    }

    public NamespaceRecoveryPreview preview(Recovery request) {
        requireAdmin();
        var row = allocations.selectByPrimaryKey(request.allocationId());
        if (row == null || !Set.of("ACTIVE","EXPIRED","STOPPED").contains(row.getLifecycle()))
            throw new IllegalArgumentException("该分配尚未进入待回收状态");
        if (Set.of("default","platform-system").contains(row.getNamespace())) throw new IllegalArgumentException("系统空间受保护");
        if (allocations.selectByClusterAndNs(row.getClusterId(), row.getNamespace()).stream()
                .anyMatch(other -> !row.getId().equals(other.getId())))
            throw new IllegalArgumentException("空间还有其他分配，需先核对归属");
        namespaces.assertTenantNamespaceName(row.getNamespace());
        namespaces.requireEditable(row.getClusterId(), row.getNamespace());
        var preview = lifecycle.recoveryPreview(row.getClusterId(), row.getNamespace());
        boolean legacy = "ACTIVE".equals(row.getLifecycle()) && row.getExpiresAt() == null && row.getNamespaceUid() == null;
        if (preview.uid() == null || preview.uid().isBlank() || (!legacy && !preview.uid().equals(row.getNamespaceUid()))) throw new IllegalArgumentException("空间 UID 已改变");
        return preview;
    }

    @Transactional
    public void restore(Recovery request) {
        requireAdmin();
        var row = allocations.lock(request.allocationId());
        if (row == null || !"STOPPED".equals(row.getLifecycle()) || expired(row))
            throw new IllegalArgumentException("仅可恢复仍在有效期内且已停止的空间");
        var impact = preview(request);
        if (!impact.uid().equals(request.uid())) throw new IllegalArgumentException("请重新预览空间");
        allocations.transition(row.getId(), "RESTORING", null);
    }

    @Transactional
    public void reclaim(Recovery request, boolean delete) {
        requireAdmin();
        var row = allocations.lock(request.allocationId());
        if (row == null) throw new IllegalArgumentException("分配不存在");
        var preview = preview(request);
        if (delete && (!expired(row) || !Set.of("EXPIRED","STOPPED").contains(row.getLifecycle())))
            throw new IllegalArgumentException("仅可删除已到期并进入回收状态的空间");
        boolean manual = "ACTIVE".equals(row.getLifecycle());
        if (!preview.uid().equals(request.uid()) || ((delete || manual) && !row.getNamespace().equals(request.confirmation())))
            throw new IllegalArgumentException("请重新预览并确认空间");
        if (!delete && "STOPPED".equals(row.getLifecycle())) return;
        if (manual && row.getNamespaceUid() == null) allocations.bindUid(row.getId(), preview.uid());
        allocations.transition(row.getId(), delete ? "DELETING" : "STOPPING", null);
    }
}

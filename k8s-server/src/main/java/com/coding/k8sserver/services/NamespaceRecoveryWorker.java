package com.coding.k8sserver.services;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.constants.SystemConstant;
import com.coding.common.security.NamespaceOwnership;
import com.coding.common.security.NamespaceProtection;
import com.coding.common.utils.K8sNaming;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetList;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.Getter;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleRef;
import io.fabric8.kubernetes.api.model.rbac.Subject;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.Serial;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 核对命名空间回收进度并处理重试。 */
@Slf4j
@Service
@ConfigurationProperties(prefix = "platform.namespace")
@RequiredArgsConstructor
public class NamespaceRecoveryWorker {
    private static final String MARKER = "platform.coding.com/recovery-allocation";
    private static final String QUOTA = "platform-recovery";
    private final PlatformTenantNamespaceMapper allocations;
    private final PlatformTenantMapper tenants;
    private final PlatformRbacTemplateMapper templates;
    private final KubernetesClientFactory clients;
    private final TransactionTemplate tx;
    @Setter
    @Getter
    private List<String> protectedNamespaces = List.of();

    /** 核对回收任务和集群资源的实际状态。 */
    @Scheduled(fixedDelayString = "${platform.namespace.recovery-interval-ms:30000}")
    public void reconcile() {
        for (String id : allocations.due()) {
            try {
                process(id, null);
            } catch (RuntimeException e) {
                log.warn("处理回收记录失败 allocation={}", id, FailureDiagnostics.diagnostic(e));
            }
        }
    }

    /** 重新发起命名空间回收。 */
    public void retry(String id, String expectedState) {
        if (id == null || expectedState == null) {
            throw new IllegalArgumentException("请刷新回收列表");
        }
        process(id, expectedState);
    }

    /** 处理单条回收记录并推进当前阶段。 */
    private void process(String id, String expectedState) {
        try {
            tx.executeWithoutResult(ignored -> {
                PlatformTenantNamespace row = allocations.lock(id);
                if (expectedState != null && (row == null || !expectedState.equals(row.getLifecycle())
                        || !Set.of("STOPPING","DELETING","RESTORING","ACTIVE").contains(expectedState)
                        || ("ACTIVE".equals(expectedState) && (row.getExpiresAt() == null || row.getExpiresAt() > System.currentTimeMillis())))) {
                    throw new IllegalStateException("任务状态已变化，请刷新");
                }
                if (row == null) {
                    return;
                }
                try {
                    allocations.attempted(id);
                    advance(row);
                } catch (RuntimeException e) {
                    throw new ReconcileFailure(row.getLifecycle(), row.getExpiresAt(), e);
                }
            });
        } catch (ReconcileFailure failure) {
            // 回滚后仅持久化本地回收保护提示，集群和数据库异常可能带有请求正文。
            String reason = failure.getCause() instanceof RecoveryBlockedException blocked
                    ? blocked.getMessage() : "集群操作失败，请核对集群连接和访问权限";
            tx.executeWithoutResult(ignored -> {
                PlatformTenantNamespace row = allocations.lock(id);
                if (row != null && failure.state.equals(row.getLifecycle()) && Objects.equals(failure.expiresAt, row.getExpiresAt())) {
                    allocations.transition(id, row.getLifecycle(), reason.substring(0, Math.min(990, reason.length())));
                }
            });
            log.warn("空间生命周期操作待重试，allocation={}", id, FailureDiagnostics.diagnostic(failure.getCause()));
            if (expectedState != null) {
                throw new IllegalStateException("重试未完成，请查看待回收空间中的失败原因");
            }
        }
    }

    /** 只允许回收流程自身生成的阻断原因写入分配记录，外部异常不属于这一类。 */
    private static final class RecoveryBlockedException extends IllegalStateException {
        @Serial
        private static final long serialVersionUID = 1L;

        private RecoveryBlockedException(String message) {
            super(message);
        }

        private RecoveryBlockedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 记录核对失败的阶段与过期时间。 */
    private static final class ReconcileFailure extends RuntimeException {
        private final String state;
        private final Long expiresAt;
        ReconcileFailure(String state, Long expiresAt, RuntimeException cause) {
            super(cause);
            this.state = state;
            this.expiresAt = expiresAt;
        }
    }

    /** 按集群现状推进一轮回收。已请求删除的资源要等后续轮次确认消失。 */
    void advance(PlatformTenantNamespace row) {
        String state = row.getLifecycle();
        if ("ACTIVE".equals(state) && (row.getExpiresAt() == null || row.getExpiresAt() > System.currentTimeMillis())) {
            return;
        }
        if (!Set.of("ACTIVE", "STOPPING", "RESTORING", "DELETING").contains(state)) {
            return;
        }
        String ns = row.getNamespace();
        if (NamespaceProtection.protectedSpace(ns, protectedNamespaces)) {
            throw new RecoveryBlockedException("受保护空间，已停止回收操作");
        }
        String uid = row.getNamespaceUid();
        if (uid == null || uid.isBlank()) {
            throw new RecoveryBlockedException("缺少原空间 UID");
        }

        KubernetesClient client = clients.getAdminClient(row.getClusterId());
        Namespace live = client.namespaces().withName(ns).get();
        boolean deletionRequested = "DELETING".equals(state);
        if (live == null && deletionRequested) {
            // 只有删除任务确认原空间已消失，才允许清理平台记录。
            cleanupDeletedNamespace(row);
            return;
        }
        if (live == null || !uid.equals(live.getMetadata().getUid())) {
            throw new RecoveryBlockedException("原空间不存在或 UID 已改变，请核对");
        }
        // 同一集群中的这个空间必须唯一对应当前分配和租户。
        checkExclusive(row);
        String label = live.getMetadata().getLabels().get(NamespaceOwnership.LABEL);
        String request = live.getMetadata().getAnnotations().get("platform.coding/namespace-request");
        if ((label != null && !row.getId().equals(label)) || (request != null && !row.getId().equals(request))) {
            throw new RecoveryBlockedException("空间上的分配 ID 或原申请标识不符");
        }

        boolean terminating = live.getMetadata().getDeletionTimestamp() != null;
        if (terminating && !deletionRequested) {
            throw new RecoveryBlockedException("命名空间正在删除");
        }
        if (terminating) {
            allocations.transition(row.getId(), state, "等待集群完成删除，请检查剩余资源和 finalizer");
            return;
        }

        PlatformTenant tenant = tenants.selectByPrimaryKey(row.getTenantId());
        String sa = K8sNaming.tenantServiceAccount(tenant.getServiceAccount());
        if ("ACTIVE".equals(state) || "STOPPING".equals(state)) {
            RoleBinding binding = client.rbac().roleBindings().inNamespace(ns).withName(sa).get();
            if (binding != null) {
                // 只撤销原角色模板授予当前租户服务账号的权限。
                requireBinding(binding, sa, expectedRole(row));
                // 本轮到此为止，下一轮确认绑定消失后再标记过期或停用工作负载。
                client.resource(binding).lockResourceVersion(binding.getMetadata().getResourceVersion()).delete();
                return;
            }
        }

        switch (state) {
            // 到期只撤销访问，保留工作负载等待管理员处理。
            case "ACTIVE" -> allocations.transition(row.getId(), "EXPIRED", null);
            // 停用时先限制新 Pod 创建，再处理已有工作负载。
            case "STOPPING" -> stopPods(row, client, ns);
            case "DELETING" -> {
                // 发起删除前重新检查阻塞项和仍然存在的租户绑定。
                allocations.requireDeletable(row);
                RoleBinding binding = client.rbac().roleBindings().inNamespace(ns).withName(sa).get();
                if (binding != null) {
                    // 同名绑定的主体或角色不符时，禁止删除整个空间。
                    requireBinding(binding, sa, expectedRole(row));
                }
                // 仅提交这个版本的删除请求，关联记录留待后续轮次清理。
                client.resource(live).lockResourceVersion(live.getMetadata().getResourceVersion()).delete();
            }
            // 恢复时先解除回收配额，再恢复任务和租户访问。
            case "RESTORING" -> restoreNamespace(row, client, live, sa);
            default -> throw new IllegalStateException(state);
        }
    }

    /** 原空间已消失，在当前事务内清理关联数据，最后删除分配记录。 */
    private void cleanupDeletedNamespace(PlatformTenantNamespace row) {
        // 无法再从集群核对归属，仍须确认台账中的唯一分配。
        checkExclusive(row);
        // 等待集群删除期间可能新增阻塞项，清账前重新检查。
        allocations.requireDeletable(row);
        // 根据应用和中间件的归属释放已分配的网关端口。
        allocations.releasePorts(row);
        // 按应用归属和原空间 UID 清除应用引用。
        allocations.removeReferences(row);
        // 仅移除本次分配下中间件实例的暴露配置。
        allocations.removeExposures(row);
        // 先根据流水线 ID 标记历史运行记录所属的空间已回收。
        allocations.retirePipelineRuns(row);
        // 保留运行历史，删除本次分配的流水线定义。
        allocations.removePipelines(row);
        // 只清理当前租户在本次分配下的快照计划。
        allocations.removePlans(row);
        // 关闭仍待审批或执行失败的申请。
        allocations.closeRequests(row);
        // 应用按原空间 UID 和分配归属软删除。
        allocations.retireApplications(row);
        // 中间件按租户、集群、空间和分配记录软删除。
        allocations.retireMiddleware(row);
        if (allocations.deleteByPrimaryKey(row.getId()) != 1) {
            throw new RecoveryBlockedException("分配记录发生变化");
        }
    }

    /** 已核对空间归属。若回收配额仍在，解除配额后留待下一轮恢复工作负载和访问权限。 */
    private void restoreNamespace(PlatformTenantNamespace row, KubernetesClient client, Namespace live, String sa) {
        if (row.getExpiresAt() != null && row.getExpiresAt() <= System.currentTimeMillis()) {
            // 交回过期处理分支，由下一轮撤销访问。
            allocations.transition(row.getId(), "ACTIVE", "续期时间已过，等待撤销访问");
            return;
        }
        String ns = row.getNamespace();
        // 根据原角色模板确定应授予的集群角色，缺少模板时停止恢复。
        String role = expectedRole(row);
        // 解除配额前确认空间标签仍属于本次分配，缺失时补齐。
        NamespaceAllocationLabels.ensureVerified(client, live, row.getId());
        Resource<RoleBinding> resource = client.rbac().roleBindings().inNamespace(ns).withName(sa);
        RoleBinding existing = resource.get();
        if (existing != null) {
            // 同名绑定冲突时，保留回收配额及任务的暂停状态。
            requireBinding(existing, sa, role);
        }

        ResourceQuota quota = client.resourceQuotas().inNamespace(ns).withName(QUOTA).get();
        if (quota != null) {
            if (!row.getId().equals(quota.getMetadata().getLabels().get(MARKER))) {
                throw new RecoveryBlockedException("回收配额归属不符");
            }
            // 只删除已核对过的配额版本，下一轮再确认它已消失。
            client.resource(quota).lockResourceVersion(quota.getMetadata().getResourceVersion()).delete();
            return;
        }

        // 只恢复本次分配暂停的定时任务，保留其他任务原有的暂停状态。
        for (CronJob cron : client.batch().v1().cronjobs().inNamespace(ns).list().getItems()) {
            if (!row.getId().equals(cron.getMetadata().getAnnotations().get(MARKER))) {
                continue;
            }
            cron.getMetadata().getAnnotations().remove(MARKER);
            cron.getSpec().setSuspend(false);
            client.resource(cron).lockResourceVersion().update();
        }
        // 提醒曾被回收配额阻止的 ReplicaSet 重试，更新冲突不阻断授权。
        wakeBlockedReplicaSets(client, ns);

        // 恢复工作负载期间绑定可能变化，重新读取后再决定校验还是补建。
        existing = resource.get();
        if (existing != null) {
            requireBinding(existing, sa, role);
        } else {
            // 将空间内的角色绑定到系统命名空间中的租户服务账号。
            RoleBinding binding = new RoleBindingBuilder()
                    .withNewMetadata().withName(sa).withNamespace(ns).endMetadata()
                    .withNewRoleRef().withApiGroup("rbac.authorization.k8s.io")
                        .withKind("ClusterRole").withName(role).endRoleRef()
                    .addNewSubject().withKind("ServiceAccount").withName(sa)
                        .withNamespace(SystemConstant.SYSTEM_NAMESPACE).endSubject()
                    .build();
            client.rbac().roleBindings().inNamespace(ns).resource(binding).create();
        }
        // 已有绑定校验通过或新绑定创建成功后，才将分配标为可用。
        allocations.transition(row.getId(), "ACTIVE", null);
    }

    // 停止期间反复被回收配额拒绝的 ReplicaSet 可能仍在退避。仅触发一次重新协调，
    // 不修改副本数或 Pod 模板。即使更新冲突，原生控制器仍会重试，不阻塞恢复授权。
    private void wakeBlockedReplicaSets(KubernetesClient client, String ns) {
        try {
            NonNamespaceOperation<ReplicaSet, ReplicaSetList, RollableScalableResource<ReplicaSet>> sets =
                    client.apps().replicaSets().inNamespace(ns);
            for (ReplicaSet rs : sets.list().getItems()) {
                if (!blockedByRecoveryQuota(rs)) {
                    continue;
                }
                ObjectMeta meta = rs.getMetadata();
                try {
                    Map<String, Map<String, Object>> patch = Map.of("metadata", Map.of(
                            "resourceVersion", meta.getResourceVersion(),
                            "uid", meta.getUid(),
                            "annotations", Map.of("platform.coding.com/recovery-retry", meta.getResourceVersion())));
                    sets.withName(meta.getName()).patch(PatchContext.of(PatchType.JSON_MERGE), Serialization.asJson(patch));
                } catch (KubernetesClientException e) {
                    log.warn("等待 ReplicaSet 自行重试 {}/{} code={}", ns, meta.getName(), e.getCode());
                }
            }
        } catch (KubernetesClientException e) {
            log.warn("无法检查待恢复的 ReplicaSet namespace={} code={}", ns, e.getCode());
        }
    }

    static boolean blockedByRecoveryQuota(ReplicaSet rs) {
        if (rs.getMetadata().getDeletionTimestamp() != null || rs.getSpec() == null || rs.getStatus() == null
                || !Objects.equals(0, rs.getStatus().getReplicas())
                || Objects.requireNonNullElse(rs.getSpec().getReplicas(), 0) <= 0) {
            return false;
        }
        return rs.getStatus().getConditions().stream().anyMatch(c ->
                "ReplicaFailure".equals(c.getType()) && "True".equals(c.getStatus())
                        && "FailedCreate".equals(c.getReason()) && recoveryQuotaMessage(c.getMessage()));
    }

    private static boolean recoveryQuotaMessage(String message) {
        return message != null && message.contains("exceeded quota: " + QUOTA + ",") && message.contains("count/pods");
    }

    private String expectedRole(PlatformTenantNamespace row) {
        PlatformRbacTemplate template = templates.selectByPrimaryKey(row.getRoleTemplateId());
        if (template == null) {
            throw new RecoveryBlockedException("原角色模板不存在，请核对分配");
        }
        return K8sNaming.templateClusterRole(template.getName());
    }

    static void requireBinding(RoleBinding binding, String sa, String role) {
        RoleRef ref = binding.getRoleRef();
        List<Subject> subjects = binding.getSubjects();
        if (ref == null || !"ClusterRole".equals(ref.getKind()) || !"rbac.authorization.k8s.io".equals(ref.getApiGroup())
                || !role.equals(ref.getName()) || subjects == null || subjects.size() != 1
                || binding.getMetadata() == null || !sa.equals(binding.getMetadata().getName())
                || binding.getMetadata().getDeletionTimestamp() != null) {
            throw new RecoveryBlockedException("同名 RoleBinding 的角色、主体数量或状态与分配不符");
        }
        Subject subject = subjects.getFirst();
        if (!"ServiceAccount".equals(subject.getKind()) || !sa.equals(subject.getName())
                || !SystemConstant.SYSTEM_NAMESPACE.equals(subject.getNamespace())
                || (subject.getApiGroup() != null && !subject.getApiGroup().isEmpty())) {
            throw new RecoveryBlockedException("RoleBinding 绑定的服务账号与分配不符");
        }
    }

    /**
     * 推进回收范围内 Pod 的停止流程。
     *
     * @param client 访问目标集群的客户端
     */
    private void stopPods(PlatformTenantNamespace row, KubernetesClient client, String ns) {
        ResourceQuota quota = client.resourceQuotas().inNamespace(ns).withName(QUOTA).get();
        if (quota == null) {
            client.resourceQuotas().inNamespace(ns).resource(new ResourceQuotaBuilder()
                    .withNewMetadata().withName(QUOTA).withNamespace(ns).addToLabels(MARKER, row.getId()).endMetadata()
                    .withNewSpec().withHard(Map.of("count/pods", new Quantity("0"))).endSpec().build()).create();
            return;
        }
        if (!row.getId().equals(quota.getMetadata().getLabels().get(MARKER))) {
            throw new RecoveryBlockedException("存在同名回收配额，归属不符");
        }
        // 核实配额确实把 Pod 数量限制为零，并检查作用范围，不能只确认配额对象存在。
        if (quota.getSpec() == null || quota.getSpec().getHard() == null
                || !new Quantity("0").equals(quota.getSpec().getHard().get("count/pods"))
                || (quota.getSpec().getScopes() != null && !quota.getSpec().getScopes().isEmpty())
                || quota.getSpec().getScopeSelector() != null || quota.getStatus() == null || quota.getStatus().getHard() == null
                || !new Quantity("0").equals(quota.getStatus().getHard().get("count/pods"))) {
            throw new RecoveryBlockedException("正在等待 Pod 数量配额生效");
        }
        verifyPodAdmission(client, ns);
        List<Pod> pods = client.pods().inNamespace(ns).list().getItems();
        List<CronJob> jobs = client.batch().v1().cronjobs().inNamespace(ns).list().getItems();
        if (!row.getNamespaceUid().equals(client.namespaces().withName(ns).require().getMetadata().getUid())) {
            throw new RecoveryBlockedException("空间 UID 已改变");
        }
        if (pods.stream().anyMatch(p -> p.getSpec().getVolumes() != null && p.getSpec().getVolumes().stream().anyMatch(v -> v.getEphemeral() != null))) {
            throw new RecoveryBlockedException("有 Pod 使用临时 PVC，需先迁移数据");
        }
        Set<String> podUids = pods.stream().map(p -> p.getMetadata().getUid()).collect(Collectors.toSet());
        // 删除 Pod 前检查由其持有的 PVC，避免连带回收卷声明。
        if (client.persistentVolumeClaims().inNamespace(ns).list().getItems().stream().anyMatch(pvc -> pvc.getMetadata()
                .getOwnerReferences().stream().anyMatch(owner -> "Pod".equals(owner.getKind()) && podUids.contains(owner.getUid())))) {
            throw new RecoveryBlockedException("存在由 Pod 持有的 PVC，需先迁移数据");
        }
        for (CronJob cron : jobs) {
            if (!Boolean.TRUE.equals(cron.getSpec().getSuspend())) {
                cron.getMetadata().getAnnotations().put(MARKER, row.getId());
                cron.getSpec().setSuspend(true);
                client.resource(cron).lockResourceVersion().update();
            }
        }
        for (Pod pod : pods) {
            if (pod.getMetadata().getDeletionTimestamp() == null) {
                client.resource(pod).lockResourceVersion(pod.getMetadata().getResourceVersion()).delete();
            }
        }
        if (pods.isEmpty()) {
            allocations.transition(row.getId(), "STOPPED", null);
        }
    }

    private void checkExclusive(PlatformTenantNamespace row) {
        List<PlatformTenantNamespace> owners = allocations.selectByClusterAndNs(row.getClusterId(), row.getNamespace());
        // 回收必须能唯一定位到原分配，租户和命名空间 UID 也要一致。
        if (owners.size() != 1 || !row.getId().equals(owners.getFirst().getId())
                || !row.getTenantId().equals(owners.getFirst().getTenantId())
                || !row.getNamespaceUid().equals(owners.getFirst().getNamespaceUid())) {
            throw new RecoveryBlockedException("无法确认空间的唯一分配，请核实归属");
        }
    }

    void verifyPodAdmission(KubernetesClient client, String ns) {
        Pod probe = new PodBuilder()
                .withNewMetadata().withNamespace(ns).withGenerateName("recovery-check-").endMetadata()
                .withNewSpec().addNewContainer().withName("check").withImage("registry.k8s.io/pause:3.10")
                .withNewResources().addToRequests("cpu", new Quantity("1m")).addToLimits("cpu", new Quantity("1m"))
                .addToRequests("memory", new Quantity("1Mi")).addToLimits("memory", new Quantity("1Mi"))
                .endResources().endContainer().endSpec().build();
        try {
            // 通过试创建验证准入拦截，不在待回收的空间中实际创建 Pod。
            client.resource(probe).dryRun().create();
        } catch (KubernetesClientException e) {
            String reason = Objects.toString(e.getMessage(), "");
            // 仅认可指定回收配额对 Pod 数量的拒绝，其他 403 不能证明回收保护已生效。
            if (e.getCode() == 403 && recoveryQuotaMessage(reason)) {
                return;
            }
            throw new RecoveryBlockedException("无法验证回收配额的准入结果，请核对集群权限和准入策略", e);
        }
        throw new RecoveryBlockedException("集群仍允许创建 Pod，等待回收配额生效");
    }
}

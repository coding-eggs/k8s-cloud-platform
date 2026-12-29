package com.coding.k8sserver.services;

import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.models.k8s.SnapshotRunMessages;
import com.coding.common.models.k8s.SnapshotSchedule;
import com.coding.data.mapper.auth.*;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.snapshot.SnapshotAutomationOperations;
import com.coding.k8score.operations.snapshot.SnapshotAutomationOperations.SnapshotProgress;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** 按调度周期推进快照自动化任务。 */
@Slf4j
@Service
public class SnapshotAutomationWorker {
    private final SnapshotAutomationMapper records;
    private final PlatformTenantNamespaceMapper allocations;
    private final PlatformTenantMapper tenants;
    private final PermissionClosureService rights;
    private final KubernetesClientFactory clients;
    private final TransactionTemplate tx;
    private final String readerImage;

    /**
     * 配置快照计划的入队和执行。每个步骤通过事务模板独立处理，验证任务还会按发起时的身份复核权限。
     *
     * @param records 读取到期计划并保存任务进度
     * @param allocations 核对目标命名空间的分配状态和有效期
     * @param tenants 核对租户是否启用
     * @param clients 访问执行快照操作的集群
     * @param tx 包裹单次入队或推进操作的事务模板
     * @param users 查询验证任务的发起人
     * @param platformRoles 查询发起人的平台角色
     * @param tenantRoles 查询发起人的租户角色
     * @param permissions 解析角色对应的权限
     * @param image 快照验证时读取恢复数据的容器镜像
     */
    public SnapshotAutomationWorker(SnapshotAutomationMapper records, PlatformTenantNamespaceMapper allocations,
             PlatformTenantMapper tenants, KubernetesClientFactory clients, TransactionTemplate tx,
             PlatformUserMapper users, PlatformUserRoleMapper platformRoles, PlatformUserTenantRoleMapper tenantRoles,
             PlatformPermissionMapper permissions, @Value("${platform.snapshot.verification-image:busybox:1.36.1}") String image) {
        this.records=records;
        this.allocations=allocations;
        this.tenants=tenants;
        this.clients=clients;
        this.tx=tx;
        this.rights=new PermissionClosureService(users,platformRoles,tenantRoles,permissions);
        this.readerImage=image;
    }

    /** 处理当前到期的快照自动化任务。 */
    @Scheduled(fixedDelayString="${platform.snapshot.tick-ms:10000}")
    public void tick() {
        long now=System.currentTimeMillis();
        for (String id : records.due(now)) {
            // 每个到期计划各用一个事务入队，单个计划失败不会中断其他计划。
            isolated(() -> enqueue(id,now));
        }
        for (String id : records.work()) {
            // 每条运行记录单独推进，重新取当前时间判断本次处理是否已超时。
            isolated(() -> advance(id,System.currentTimeMillis()));
        }
    }

    private void isolated(Runnable step) {
        try {
            tx.executeWithoutResult(ignored -> step.run());
        } catch (RuntimeException error) {
            log.warn("快照任务本轮事务失败，下一轮重新读取状态", SnapshotRunMessages.forLog(error));
        }
    }

    void enqueue(String id,long now) {
        // 取锁后重新核对暂停状态和下次执行时间，避免其他调度实例重复生成同一批次。
        SnapshotPlan plan=records.lockPlan(id);
        if (plan==null || plan.isPaused() || plan.getNextAt()>now) {
            return;
        }
        SnapshotSchedule schedule=new SnapshotSchedule(plan.getLocalTime(),plan.getZoneId());
        // 按计划时区取最近的到期点，跨过多个周期时本轮只生成一次运行。
        long due=schedule.latest(now);
        SnapshotRun run=new SnapshotRun();
        run.setId(UUID.randomUUID().toString().replace("-",""));
        run.setPlanId(plan.getId());
        run.setAllocationId(plan.getAllocationId());
        run.setOwnerName(plan.getOwnerName());
        run.setPlatformScope(plan.isPlatformScope());
        run.setOwnerToken(UUID.randomUUID().toString());
        run.setKind("SNAPSHOT");
        run.setState("PENDING");
        run.setStartedAt(now);
        run.setDueAt(due);
        run.setSnapshotName("ss-"+plan.getId()+"-"+due);
        // 先写入带分配标识和到期时间的待执行记录，再推进计划。
        records.insertRun(run);
        // 下次时间从当前时刻推算，避免逐次补排已错过的周期。
        plan.setNextAt(schedule.next(now));
        // 在同一事务中保存计划进度，更新失败时本次新增的运行记录一并回滚。
        records.schedule(plan);
    }

    /** 依据已记录的快照任务阶段推进创建、验证或清理。 */
    void advance(String id, long now) {
        // 先锁定运行记录，再锁定原空间分配和可选的快照计划。
        SnapshotRun run = records.lockRun(id);
        if (run == null || (!"PENDING".equals(run.getState()) && !run.isCleanupPending())) {
            return;
        }
        PlatformTenantNamespace allocation = allocations.lock(run.getAllocationId());
        SnapshotPlan plan = run.getPlanId() == null ? null : records.lockPlan(run.getPlanId());
        try {
            boolean verifying = "VERIFY".equals(run.getKind());
            if (verifying && run.isCleanupPending()) {
                // 补偿清理独立校验原命名空间和临时资源身份，不能重新创建资源。
                cleanupVerification(run, allocation);
                records.progress(run);
                return;
            }
            // 手动验证需复查创建人的权限，计划任务仍按原空间分配执行。
            requireScope(allocation, run, verifying, now);
            if (!verifying && (!"SNAPSHOT".equals(run.getKind()) || plan == null
                    || plan.getAllocationId() == null || !plan.getAllocationId().equals(run.getAllocationId()))) {
                throw new IllegalStateException(SnapshotRunMessages.PLAN_CHANGED);
            }
            // 观察端核对空间 UID，同名重建后不能沿用旧任务。
            KubernetesClient admin = clients.getAdminClient(allocation.getClusterId());
            String observed = namespaceUid(admin, allocation);
            if (observed == null || (allocation.getNamespaceUid() != null && !allocation.getNamespaceUid().equals(observed))
                    || (run.getNamespaceUid() != null && !run.getNamespaceUid().equals(observed))) {
                throw new IllegalStateException(SnapshotRunMessages.NAMESPACE_CHANGED);
            }
            if (run.getNamespaceUid() == null) {
                // 首次观察先提交空间 UID，下一轮才能发起资源创建。
                run.setNamespaceUid(observed);
                records.progress(run);
                return;
            }
            // 创建资源仍使用当前分配对应的租户凭据。
            KubernetesClient tenant = clients.getTenantClient(allocation.getClusterId(), allocation.getTenantId());
            SnapshotAutomationOperations ops = new SnapshotAutomationOperations(tenant, admin, allocation.getNamespace());
            if (run.isCleanupPending()) {
                // 验证任务的清理已经单独处理，这里仅轮转计划快照。
                run.setCleanupPending(!rotate(plan, ops));
            } else {
                // 超时后仍检查已创建资源的最终结果，不再创建验证卷或读取 Pod。
                boolean elapsed = expired(run, now);
                // 验证任务按读取结果区分完成和等待，快照任务直接使用创建流程返回的进度。
                SnapshotProgress result = verifying
                        ? (ops.verify(run, readerImage, elapsed) ? SnapshotProgress.READY : SnapshotProgress.WAITING)
                        : ops.snapshot(run, plan, elapsed);
                // 尚未完成的任务保留游标和 UID，进入终态后才决定后续清理及通知。
                applyProgress(run, plan, result, elapsed, now);
            }
        } catch (RuntimeException e) {
            // 保留异常类型、调用栈和集群状态码，运行记录仅使用可公开的业务提示。
            String reason = shortMessage(e);
            log.warn("快照任务处理异常 run={} kind={} snapshot={} cleanup={} status={} reason={}",
                    id, run.getKind(), run.getSnapshotName(), run.isCleanupPending(),
                    e instanceof KubernetesClientException k ? k.getCode() : null, reason, SnapshotRunMessages.forLog(e));
            if (run.isCleanupPending()) {
                boolean operatorReview = e instanceof SnapshotAutomationOperations.UnprovenIdentity || e instanceof InactiveScope;
                run.setCleanupPending(!operatorReview);
                // 清理异常不覆盖原执行结果，身份无法证明时停止自动删除。
                run.setMessage(SnapshotRunMessages.withCleanup(run.getMessage(), operatorReview, reason));
            } else if (!expired(run, now) && retryable(e)) {
                run.setMessage(SnapshotRunMessages.pending(reason));
            } else {
                fail(run, plan, reason, now);
            }
        }
        records.progress(run);
    }

    /** 最后一轮拿到成功结果仍记成功，只有继续等待的任务才按超时处理。 */
    private void applyProgress(SnapshotRun run, SnapshotPlan plan, SnapshotProgress result, boolean elapsed, long now) {
        if (result == SnapshotProgress.SKIPPED) {
            finish(run, "SKIPPED", SnapshotRunMessages.SKIPPED, now);
        } else if (result == SnapshotProgress.WAITING && elapsed) {
            // 只附带受控的等待原因，历史任务可能存有调度器或驱动的异常原文。
            fail(run, plan, SnapshotRunMessages.timeout(run.getMessage()), now);
        } else if (result == SnapshotProgress.READY) {
            String message = "VERIFY".equals(run.getKind()) ? SnapshotRunMessages.VERIFIED : SnapshotRunMessages.READY;
            finish(run, "SUCCEEDED", message, now);
            run.setCleanupPending(true);
        }
    }

    private String namespaceUid(KubernetesClient admin,PlatformTenantNamespace row) {
        Namespace ns=admin.namespaces().withName(row.getNamespace()).get();
        return ns==null || ns.getMetadata().getDeletionTimestamp()!=null ? null : ns.getMetadata().getUid();
    }

    /** 仅在原命名空间内按确切身份清理验证资源，创建人失去权限后仍可执行补偿。 */
    void cleanupVerification(SnapshotRun run,PlatformTenantNamespace row) {
        if (run.getNamespaceUid()==null) { run.setCleanupPending(false); return; }
        if (row==null) {
            throw new SnapshotAutomationOperations.UnprovenIdentity("原空间分配已回收，需运维核对临时 Pod/PVC sv-"+run.getId());
        }
        KubernetesClient admin=clients.getAdminClient(row.getClusterId());
        if (!run.getNamespaceUid().equals(namespaceUid(admin,row))) {
            // 原命名空间已不存在或正在删除，不能操作后来同名的命名空间。
            run.setCleanupPending(false);
            return;
        }
        // 清理时只删除该任务能证明归属的资源，先等 Pod 消失再处理 PVC。
        SnapshotAutomationOperations ops=new SnapshotAutomationOperations(admin,admin,row.getNamespace());
        run.setCleanupPending(!ops.cleanup(run));
        if (!run.isCleanupPending()) {
            run.setMessage(SnapshotRunMessages.outcome(run.getMessage()));
        }
    }

    private void requireScope(PlatformTenantNamespace row,SnapshotRun run,boolean verifying,long now) {
        if (row==null || !"ACTIVE".equals(row.getLifecycle()) || (row.getExpiresAt()!=null && row.getExpiresAt()<=now)) {
            throw new InactiveScope(SnapshotRunMessages.ALLOCATION_EXPIRED);
        }
        PlatformTenant tenant=tenants.selectByPrimaryKey(row.getTenantId());
        if (tenant==null || !Objects.equals(tenant.getStatus(),(byte)1)) {
            throw new InactiveScope(SnapshotRunMessages.TENANT_DISABLED);
        }
        // 验证任务按创建时的租户或平台身份复查，定时备份不依赖创建人仍在原租户。
        if (verifying && !rights.permissions(run.getOwnerName(),run.isPlatformScope() ? null : row.getTenantId())
                .contains("tenant:volumesnapshot:verify")) {
            throw new InactiveScope(SnapshotRunMessages.ACCESS_REVOKED);
        }
    }

    /** 快照任务的目标范围已不再生效。 */
    private static final class InactiveScope extends IllegalStateException {
        InactiveScope(String reason) { super(reason); }
    }

    boolean rotate(SnapshotPlan plan, SnapshotAutomationOperations ops) {
        List<SnapshotRun> retained=records.retained(plan.getId());
        boolean done=true;
        int available=0;
        for (SnapshotRun old : retained) {
            if (available < plan.getRetainCount()) {
                // 仅仍归本计划且就绪的快照计入保留份数。
                available += ops.isRetainedReady(old) ? 1 : 0;
                continue;
            }
            if (records.verifying(old)>0 || !ops.prune(old)) {
                done=false;
            } else {
                // 仍在验证或清理未完成的旧快照保留记录，确认清理完成后才退出保留列表。
                records.retire(old.getId());
            }
        }
        return done;
    }

    static boolean retryable(RuntimeException e) {
        if (e instanceof KubernetesClientException k) {
            return k.getCode()<=0 || k.getCode()==408 || k.getCode()==409 || k.getCode()==429 || k.getCode()>=500;
        }
        return !(e instanceof IllegalStateException || e instanceof IllegalArgumentException);
    }

    /** 仅允许已定义的校验文案进入运行记录，不直接返回下游异常正文。 */
    static String shortMessage(Throwable error) {
        if (error instanceof KubernetesClientException cluster) {
            return cluster.getCode() == 401 || cluster.getCode() == 403
                    ? SnapshotRunMessages.FORBIDDEN : SnapshotRunMessages.CLUSTER_FAILED;
        }
        if (error instanceof SnapshotAutomationOperations.UnprovenIdentity) {
            return SnapshotRunMessages.UNPROVEN;
        }
        return error instanceof IllegalStateException
                ? SnapshotRunMessages.reason(error.getMessage()) : SnapshotRunMessages.FAILED;
    }
    static boolean expired(SnapshotRun run,long now) {
        return now-run.getStartedAt()>=("VERIFY".equals(run.getKind()) ? 1_200_000L : 3_600_000L);
    }
    private void fail(SnapshotRun run,SnapshotPlan plan,String reason,long now) {
        finish(run,"FAILED",reason,now);
        // 创建响应丢失时仍可能存在临时资源，下一轮核对任务归属后再删除。
        run.setCleanupPending("VERIFY".equals(run.getKind()) && run.getNamespaceUid()!=null);
        if (plan!=null && plan.getChannel()!=null) {
            run.setNoticeState("PENDING");
        }
    }
    private void finish(SnapshotRun run,String state,String message,long now) {
        run.setState(state);
        run.setMessage(message);
        run.setFinishedAt(now);
    }
}

package com.coding.k8sserver.services;

import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.models.k8s.SnapshotSchedule;
import com.coding.data.mapper.auth.*;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.snapshot.SnapshotAutomationOperations;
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
            isolated(() -> enqueue(id,now));
        }
        for (String id : records.work()) {
            isolated(() -> advance(id,System.currentTimeMillis()));
        }
    }

    private void isolated(Runnable step) {
        try {
            tx.executeWithoutResult(ignored -> step.run());
        } catch (RuntimeException error) {
            log.warn("快照任务本轮事务失败，下一轮重新读取状态",error);
        }
    }

    void enqueue(String id,long now) {
        SnapshotPlan plan=records.lockPlan(id);
        if (plan==null || plan.isPaused() || plan.getNextAt()>now) {
            return;
        }
        SnapshotSchedule schedule=new SnapshotSchedule(plan.getLocalTime(),plan.getZoneId());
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
        records.insertRun(run);
        plan.setNextAt(schedule.next(now));
        records.schedule(plan);
    }

    /** 依据已记录的快照任务阶段推进创建、验证或清理。 */
    void advance(String id,long now) {
        SnapshotRun run=records.lockRun(id);
        if (run==null || (!"PENDING".equals(run.getState()) && !run.isCleanupPending())) {
            return;
        }
        PlatformTenantNamespace allocation=allocations.lock(run.getAllocationId());
        SnapshotPlan plan=run.getPlanId()==null ? null : records.lockPlan(run.getPlanId());
        try {
            boolean verifying="VERIFY".equals(run.getKind());
            if (verifying && run.isCleanupPending()) {
                cleanupVerification(run,allocation);
                records.progress(run);
                return;
            }
            requireScope(allocation,run,verifying,now);
            if (!verifying && (!"SNAPSHOT".equals(run.getKind()) || plan==null
                    || plan.getAllocationId()==null || !plan.getAllocationId().equals(run.getAllocationId()))) {
                throw new IllegalStateException("快照计划不存在或空间分配已变更");
            }
            KubernetesClient admin=clients.getAdminClient(allocation.getClusterId());
            String observed=namespaceUid(admin,allocation);
            if (observed==null || (allocation.getNamespaceUid()!=null && !allocation.getNamespaceUid().equals(observed))
                    || (run.getNamespaceUid()!=null && !run.getNamespaceUid().equals(observed))) {
                throw new IllegalStateException("命名空间身份已改变或正在删除");
            }
            if (run.getNamespaceUid()==null) {
                // Commit the original namespace UID before issuing any create, including on legacy allocations.
                run.setNamespaceUid(observed);
                records.progress(run);
                return;
            }
            KubernetesClient tenant=clients.getTenantClient(allocation.getClusterId(),allocation.getTenantId());
            SnapshotAutomationOperations ops=new SnapshotAutomationOperations(tenant,admin,allocation.getNamespace());
            if (run.isCleanupPending()) {
                boolean done=rotate(plan,ops);
                run.setCleanupPending(!done);
            } else {
                boolean elapsed=expired(run,now);
                SnapshotAutomationOperations.SnapshotProgress result=verifying
                        ? (ops.verify(run,readerImage,elapsed) ? SnapshotAutomationOperations.SnapshotProgress.READY
                                                      : SnapshotAutomationOperations.SnapshotProgress.WAITING)
                        : ops.snapshot(run,plan,elapsed);
                if (result==SnapshotAutomationOperations.SnapshotProgress.SKIPPED) {
                    finish(run,"SKIPPED","计划暂停期间跳过",now);
                }
                if (result==SnapshotAutomationOperations.SnapshotProgress.WAITING && elapsed) {
                    fail(run,plan,abbreviate("等待集群结果超时 "+Objects.toString(run.getMessage(),"")),now);
                }
                if (result==SnapshotAutomationOperations.SnapshotProgress.READY) {
                    finish(run,"SUCCEEDED",verifying ? "验证容器已只读挂载并读取目录" : "快照已就绪",now);
                    run.setCleanupPending(true);
                }
            }
        } catch (RuntimeException e) {
            String reason=shortMessage(e);
            if (run.isCleanupPending()) {
                boolean operatorReview=e instanceof SnapshotAutomationOperations.UnprovenIdentity || e instanceof InactiveScope;
                if (operatorReview) {
                    run.setCleanupPending(false);
                }
                String outcome=Objects.toString(run.getMessage(),"").split("\\n清理",2)[0];
                run.setMessage(abbreviate(outcome+"\n清理"+(operatorReview ? "已转人工核对：" : "待重试：")+reason));
                log.warn("快照运行 {} 等待安全清理：{}",id,reason);
            } else if (!expired(run,now) && retryable(e)) {
                run.setMessage(reason);
            } else {
                fail(run,plan,reason,now);
            }
        }
        records.progress(run);
    }

    private String namespaceUid(KubernetesClient admin,PlatformTenantNamespace row) {
        Namespace ns=admin.namespaces().withName(row.getNamespace()).get();
        return ns==null || ns.getMetadata().getDeletionTimestamp()!=null ? null : ns.getMetadata().getUid();
    }

    /** Compensating delete has its own narrow authority: no creates, original namespace UID, exact object identity. */
    void cleanupVerification(SnapshotRun run,PlatformTenantNamespace row) {
        if (run.getNamespaceUid()==null) { run.setCleanupPending(false); return; }
        if (row==null) {
            throw new SnapshotAutomationOperations.UnprovenIdentity("原空间分配已回收，需运维核对临时 Pod/PVC sv-"+run.getId());
        }
        KubernetesClient admin=clients.getAdminClient(row.getClusterId());
        if (!run.getNamespaceUid().equals(namespaceUid(admin,row))) {
            // The original namespace no longer exists or Kubernetes is already deleting it.
            run.setCleanupPending(false);
            return;
        }
        SnapshotAutomationOperations ops=new SnapshotAutomationOperations(admin,admin,row.getNamespace());
        run.setCleanupPending(!ops.cleanup(run));
        if (!run.isCleanupPending()) {
            run.setMessage(Objects.toString(run.getMessage(),"").split("\\n清理",2)[0]);
        }
    }

    private void requireScope(PlatformTenantNamespace row,SnapshotRun run,boolean verifying,long now) {
        if (row==null || !"ACTIVE".equals(row.getLifecycle()) || (row.getExpiresAt()!=null && row.getExpiresAt()<=now)) {
            throw new InactiveScope("原空间分配已失效");
        }
        PlatformTenant tenant=tenants.selectByPrimaryKey(row.getTenantId());
        if (tenant==null || !Objects.equals(tenant.getStatus(),(byte)1)) {
            throw new InactiveScope("租户已停用");
        }
        // Scheduled backups belong to an active plan. Manual verification is delegated by its creator.
        if (verifying && !rights.permissions(run.getOwnerName(),run.isPlatformScope() ? null : row.getTenantId())
                .contains("tenant:volumesnapshot:verify")) {
            throw new InactiveScope("创建人已失去当前空间的操作权限");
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
            if (available<plan.getRetainCount()) {
                if (ops.isRetainedReady(old)) {
                    available++;
                }
                continue;
            }
            if (records.verifying(old)>0 || !ops.prune(old)) {
                done=false;
            } else {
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

    static String shortMessage(Throwable e) {
        String message=Objects.toString(e.getMessage(),e.getClass().getSimpleName());
        return abbreviate(message);
    }
    static String abbreviate(String message) { return message.substring(0,Math.min(1000,message.length())); }
    static boolean expired(SnapshotRun run,long now) {
        return now-run.getStartedAt()>=("VERIFY".equals(run.getKind()) ? 1_200_000L : 3_600_000L);
    }
    private void fail(SnapshotRun run,SnapshotPlan plan,String reason,long now) {
        finish(run,"FAILED",reason,now);
        // Even if the create response was lost, recovery checks the per-run token before cleaning up.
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

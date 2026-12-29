package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.SnapshotSchedule;
import com.coding.common.models.k8s.SnapshotRunMessages;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotDTO;
import com.coding.common.security.AuthContext;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.models.NotificationChannelOption;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** 按命名空间分配范围管理快照计划和恢复验证。 */
@Service
@RequiredArgsConstructor
public class SnapshotAutomationService {
    private final AuthContext auth;
    private final PlatformTenantNamespaceMapper allocations;
    private final SnapshotAutomationMapper records;
    private final K8sClient k8s;
    private final VolumeSnapshotService snapshots;
    private final NotificationChannelService notifications;
    private final PermissionClosureService rights;

    /**
     * 快照自动化操作的租户和目标空间参数。
     *
     * @param tenantId 租户标识
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param pvcName 持久卷声明名称
     * @param className 卷快照类名称
     * @param localTime 计划执行的当地时间
     * @param zoneId 计划使用的时区
     * @param retainCount 快照保留数量
     * @param channel 通知渠道
     * @param id 操作对象标识
     * @param paused 是否暂停计划
     * @param snapshotName 快照名称
     * @param storageClassName 存储类名称
     * @param accessMode 卷访问模式
     * @param size 卷容量
     */
    @Schema(name = "SnapshotAutomationRequest", description = "指定租户及命名空间的卷快照自动化操作请求")
    public record Request(
            @Schema(description = "租户标识") String tenantId,
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "持久卷声明名称") String pvcName,
            @Schema(description = "卷快照类名称") String className,
            @Schema(description = "计划执行的当地时间") String localTime,
            @Schema(description = "计划使用的时区") String zoneId,
            @Schema(description = "快照保留数量") Integer retainCount,
            @Schema(description = "通知渠道") String channel,
            @Schema(description = "操作对象标识") String id,
            @Schema(description = "是否暂停计划") Boolean paused,
            @Schema(description = "快照名称") String snapshotName,
            @Schema(description = "存储类名称") String storageClassName,
            @Schema(description = "卷访问模式") String accessMode,
            @Schema(description = "卷容量") String size) {}
    /**
     * 快照计划及源卷信息。
     *
     * @param id 计划标识
     * @param pvcName 持久卷声明名称
     * @param className 卷快照类名称
     * @param localTime 计划执行的当地时间
     * @param zoneId 计划使用的时区
     * @param retainCount 快照保留数量
     * @param channel 通知渠道
     * @param paused 是否已暂停
     * @param nextAt 下次执行时间
     */
    @Schema(description = "卷快照计划、源卷与执行时间安排")
    public record PlanView(
            @Schema(description = "计划标识") String id,
            @Schema(description = "持久卷声明名称") String pvcName,
            @Schema(description = "卷快照类名称") String className,
            @Schema(description = "计划执行的当地时间") String localTime,
            @Schema(description = "计划使用的时区") String zoneId,
            @Schema(description = "快照保留数量") int retainCount,
            @Schema(description = "通知渠道") String channel,
            @Schema(description = "是否已暂停") boolean paused,
            @Schema(description = "下次执行时间") long nextAt) {
        static PlanView from(SnapshotPlan p) {
            return new PlanView(p.getId(),p.getPvcName(),p.getClassName(),p.getLocalTime(),p.getZoneId(),
                    p.getRetainCount(),p.getChannel(),p.isPaused(),p.getNextAt());
        }
    }
    /**
     * 快照任务运行的展示信息。
     *
     * @param id 执行记录标识
     * @param kind 执行类型
     * @param planId 关联计划标识
     * @param snapshotName 快照名称
     * @param state 执行状态
     * @param dueAt 计划执行时间
     * @param finishedAt 完成时间
     * @param message 执行结果说明
     * @param cleanupPending 是否仍需清理
     * @param noticeState 通知状态
     * @param noticeError 通知错误信息
     */
    @Schema(description = "卷快照任务的运行、清理与通知状态")
    public record RunView(
            @Schema(description = "执行记录标识") String id,
            @Schema(description = "执行类型") String kind,
            @Schema(description = "关联计划标识") String planId,
            @Schema(description = "快照名称") String snapshotName,
            @Schema(description = "执行状态") String state,
            @Schema(description = "计划执行时间") long dueAt,
            @Schema(description = "完成时间") Long finishedAt,
            @Schema(description = "执行结果说明") String message,
            @Schema(description = "是否仍需清理") boolean cleanupPending,
            @Schema(description = "通知状态") String noticeState,
            @Schema(description = "通知错误信息") String noticeError) {
        static RunView from(SnapshotRun r) {
            // 存量运行记录可能包含集群或通知渠道的诊断原文，展示时过滤，不回写历史数据。
            String message = "PENDING".equals(r.getState())
                    ? SnapshotRunMessages.pending(r.getMessage()) : SnapshotRunMessages.display(r.getMessage());
            return new RunView(r.getId(), r.getKind(), r.getPlanId(), r.getSnapshotName(), r.getState(), r.getDueAt(),
                    r.getFinishedAt(), message, r.isCleanupPending(),
                    r.getNoticeState(), SnapshotRunMessages.noticeError(r.getNoticeError()));
        }
    }
    /**
     * 当前范围内的快照计划、运行及通知渠道。
     *
     * @param plans 快照计划列表
     * @param runs 执行记录列表
     * @param channels 可用通知渠道
     */
    @Schema(description = "当前范围内的快照计划、执行记录和通知渠道")
    public record Overview(
            @Schema(description = "快照计划列表") List<PlanView> plans,
            @Schema(description = "执行记录列表") List<RunView> runs,
            @Schema(description = "可用通知渠道") List<NotificationChannelOption> channels) {}

    /** 查询快照计划和执行记录。 */
    public Overview overview(Request q) {
        PlatformTenantNamespace scope = scope(q,"tenant:volumesnapshot:read");
        return new Overview(records.plans(scope.getId()).stream().map(PlanView::from).toList(),
                records.history(scope.getId()).stream().map(RunView::from).toList(),notifications.options(scope.getTenantId()));
    }

    /** 校验分配范围和快照配置并建立自动化计划。 */
    public void create(Request q) {
        PlatformTenantNamespace scope = scope(q,"tenant:volumesnapshot:plan");
        if (q.retainCount()==null || q.retainCount()<1 || q.retainCount()>100) {
            throw invalid("成功份数必须在 1 到 100 之间");
        }
        SnapshotSchedule schedule;
        try {
            schedule = new SnapshotSchedule(q.localTime(),q.zoneId());
        } catch (RuntimeException e) {
            throw invalid("请输入有效时间和 IANA 时区");
        }
        String channel = has(q.channel()) ? q.channel() : null;
        if (channel!=null && notifications.options(scope.getTenantId()).stream().noneMatch(o -> channel.equals(o.code()))) {
            throw invalid("该通知渠道不可用");
        }
        if (!has(q.pvcName())) {
            throw invalid("请选择源 PVC");
        }
        PersistentVolumeClaimDTO query = new PersistentVolumeClaimDTO();
        query.setName(q.pvcName());
        query.setTenantId(scope.getTenantId());
        query.setClusterId(q.clusterId());
        query.setNamespace(q.namespace());
        PersistentVolumeClaimDTO pvc = k8s.get(query);
        if (pvc==null || !has(pvc.getUid()) || !"Bound".equals(pvc.getPhase())) {
            throw invalid("需要一个已绑定的源 PVC");
        }
        SnapshotPlan plan = new SnapshotPlan();
        plan.setId(id());
        plan.setAllocationId(scope.getId());
        plan.setTenantId(scope.getTenantId());
        plan.setClusterId(scope.getClusterId());
        plan.setNamespace(scope.getNamespace());
        plan.setOwnerName(auth.current().getUsername());
        plan.setPlatformScope(auth.hatTenantId()==null);
        plan.setPvcName(q.pvcName());
        plan.setPvcUid(pvc.getUid());
        plan.setClassName(snapshots.resolveClassFor(pvc,q.className(),q.clusterId()));
        plan.setLocalTime(q.localTime());
        plan.setZoneId(q.zoneId());
        plan.setNextAt(schedule.next(System.currentTimeMillis()));
        plan.setRetainCount(q.retainCount());
        plan.setChannel(channel);
        records.insertPlan(plan);
    }

    /** 暂停或恢复定时快照计划。 */
    @Transactional
    public void pause(Request q) {
        PlatformTenantNamespace scope = scope(q,"tenant:volumesnapshot:plan");
        // 锁住计划后比对命名空间分配 ID，其他分配的计划统一按不存在处理。
        SnapshotPlan plan = records.lockPlan(q.id());
        if (plan==null || !scope.getId().equals(plan.getAllocationId())) {
            throw invalid("快照计划不存在");
        }
        if (q.paused()==null) {
            throw invalid("请选择暂停或恢复");
        }
        if (plan.isPaused()==q.paused()) {
            return;
        }
        // 恢复前同时核对 PVC 名称和 UID，同名重建的 PVC 不能沿用旧计划。
        if (!q.paused()) {
            PersistentVolumeClaimDTO query = new PersistentVolumeClaimDTO();
            query.setName(plan.getPvcName());
            query.setTenantId(scope.getTenantId());
            query.setClusterId(scope.getClusterId());
            query.setNamespace(scope.getNamespace());
            PersistentVolumeClaimDTO pvc = k8s.get(query);
            if (pvc == null || !Objects.equals(plan.getPvcUid(), pvc.getUid()) || !"Bound".equals(pvc.getPhase())) {
                throw invalid("源 PVC 已更换、删除或未绑定");
            }
            snapshots.resolveClassFor(pvc, plan.getClassName(), scope.getClusterId());
        }
        plan.setPaused(q.paused());
        long now=System.currentTimeMillis();
        // 恢复时从当前时间计算下一次调度，不补排暂停期间的执行时间。
        plan.setSkipBefore(now);
        if (!plan.isPaused()) {
            plan.setNextAt(new SnapshotSchedule(plan.getLocalTime(),plan.getZoneId()).next(now));
        }
        records.schedule(plan);
    }

    /** 发起快照恢复验证。 */
    @Transactional
    public void verify(Request q) {
        PlatformTenantNamespace scope = scope(q,"tenant:volumesnapshot:verify");
        // 按空间分配记录加锁，串行处理该空间的恢复验证申请和快照保留清理。
        if (allocations.lock(scope.getId())==null) {
            throw invalid("空间分配已变更");
        }
        if (!has(q.snapshotName()) || !has(q.storageClassName()) || q.storageClassName().length()>253
                || !Set.of("ReadWriteOnce","ReadOnlyMany","ReadWriteMany","ReadWriteOncePod").contains(Objects.toString(q.accessMode(),""))
                || !has(q.size()) || q.size().length()>64 || !q.size().matches("[0-9]+(\\.[0-9]+)?([KMGTPE]i?|k|m|[eE][+-]?[0-9]+)?")) {
            throw invalid("请选择快照、存储类、访问模式和有效容量");
        }
        VolumeSnapshotDTO snapshot = snapshots.get(q.snapshotName(),scope.getTenantId(),q.clusterId(),q.namespace());
        // 恢复验证必须绑定到已就绪且未开始删除的快照，名称之外还需要 UID。
        if (snapshot==null || !has(snapshot.getUid()) || !Boolean.TRUE.equals(snapshot.getReadyToUse()) || has(snapshot.getDeletionTimestamp())) {
            throw invalid("只有就绪且未删除的快照可以验证");
        }
        snapshots.requireVerification(q.clusterId(), q.storageClassName(), snapshot);
        SnapshotRun run = new SnapshotRun();
        run.setId(id());
        run.setKind("VERIFY");
        run.setState("PENDING");
        run.setSnapshotName(snapshot.getName());
        run.setSnapshotUid(snapshot.getUid());
        run.setOwnerToken(UUID.randomUUID().toString());
        run.setAllocationId(scope.getId());
        run.setOwnerName(auth.current().getUsername());
        run.setPlatformScope(auth.hatTenantId()==null);
        run.setStorageClassName(q.storageClassName());
        run.setSize(q.size());
        run.setAccessMode(q.accessMode());
        run.setDueAt(System.currentTimeMillis());
        run.setStartedAt(run.getDueAt());
        records.insertRun(run);
    }

    /** 按当前登录视图检查操作权限，再按请求中的租户、集群和命名空间查找有效分配。 */
    private PlatformTenantNamespace scope(Request q,String permission) {
        String hat=auth.hatTenantId();
        // 租户视图必须与所选租户一致，没有租户身份时只允许平台视图继续。
        if (auth.current()==null || !has(auth.current().getUsername()) || !has(q.tenantId()) ||
                (hat==null ? !auth.isPlatformSide() : !Objects.equals(hat,q.tenantId()))) {
            throw invalid("租户身份与所选空间不匹配");
        }
        // 按当前账号及其登录视图检查权限，请求指定的目标租户不能替代调用者身份。
        if (!rights.permissions(auth.current().getUsername(),hat).contains(permission)) {
            throw invalid("无当前身份所需的快照权限");
        }
        // 权限通过后按目标租户、集群和空间核对有效分配，过期或停止的分配不能使用。
        PlatformTenantNamespace row = allocations.selectByTenantClusterNs(q.tenantId(),q.clusterId(),q.namespace());
        if (row==null) {
            throw invalid("命名空间未分配、已过期或已停止");
        }
        return row;
    }

    private static boolean has(String s) { return s!=null && !s.isBlank(); }
    private static String id() { return UUID.randomUUID().toString().replace("-",""); }
    private static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.VOLUME_SNAPSHOT_INVALID,message);
    }
}

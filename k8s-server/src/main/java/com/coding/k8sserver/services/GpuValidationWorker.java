package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.gpu.GpuValidationGroups.Group;
import com.coding.data.mapper.k8s.GpuValidationMapper;
import com.coding.data.models.k8s.GpuValidationRun;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.DraInventory;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 调度 GPU 验收，处理结果查询、日志读取和重新测试。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class GpuValidationWorker {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_RACE_RETRIES = 3;
    private final GpuValidationMapper records;
    private final KubernetesClientFactory clients;
    private final GpuValidationInventory inventory;
    private final GpuValidationJobs jobs;
    private final TransactionTemplate tx;
    private final AtomicBoolean scanning = new AtomicBoolean();

    /** 调度待处理的 GPU 验收任务。 */
    @Scheduled(fixedDelayString="${platform.gpu.validation.interval-ms:60000}", initialDelayString="${platform.gpu.validation.initial-delay-ms:30000}")
    public void schedule() {
        // 以原子标记避免同一实例重复启动扫描，这里只约束当前进程。
        if (!scanning.compareAndSet(false,true)) {
            return;
        }
        Thread.startVirtualThread(() -> {
            // 无论本轮验收扫描是否成功，都允许后续调度再次进入。
            try { tick(); }
            catch (RuntimeException e) {
                log.warn("GPU 验收盘点暂不可用，下一轮重试，异常类型={}", e.getClass().getSimpleName());
            }
            finally { scanning.set(false); }
        });
    }

    void tick() {
        for (String cluster : records.enabledClusters()) {
            try {
                // 每个集群独立盘点和推进验收，单个集群失败不阻止后续集群。
                reconcile(cluster);
            } catch (KubernetesClientException unavailable) {
                // 盘点异常可能携带集群返回的原文，只输出定位所需的集群标识和状态码。
                log.warn("GPU 验收盘点待重试，集群={}，HTTP={}", cluster, unavailable.getCode());
            } catch (RuntimeException e) {
                log.warn("GPU 验收暂时无法同步集群 {}，下一轮重试，异常类型={}", cluster, e.getClass().getSimpleName());
            }
        }
    }

    private static Map<String, Group> indexed(List<Group> groups) {
        return groups.stream().collect(Collectors.toMap(Group::groupKey, Function.identity(), (a,b) -> a, LinkedHashMap::new));
    }

    /** 查询设备组的验收记录。 */
    public List<GpuValidationView> list(String cluster, String key) {
        if (has(key)) {
            return records.history(cluster,key).stream()
                    .map(r -> view(JSON.readValue(r.getGroupJson(), Group.class), r)).toList();
        }
        // 未指定分组时重新盘点当前配置，按分组标识关联各组最近一次验收记录。
        return latestViews(cluster, inventory.current(cluster, clients.getAdminClient(cluster)));
    }

    /** 未生成或已失效的快照只表示验收状态未知，租户查询不能触发集群盘点。 */
    List<GpuValidationView> recent(String cluster) {
        // 只取当前集群和客户端对应的近期分组快照，快照失效时不会在此发起盘点。
        return latestViews(cluster, inventory.recent(cluster, clients.getAdminClient(cluster)));
    }

    private List<GpuValidationView> latestViews(String cluster, List<Group> groups) {
        if (groups.isEmpty()) {
            return List.of();
        }
        Map<String, GpuValidationRun> latest =
                records.latestForCluster(cluster).stream().collect(Collectors.toMap(GpuValidationRun::getGroupKey, Function.identity()));
        return groups.stream().map(g -> view(g, latest.get(g.groupKey()))).toList();
    }

    /** 读取验收任务的日志。 */
    public String log(String cluster, String id) {
        String content = records.archivedLog(cluster, id);
        return content == null ? "" : content;
    }

    /** 为指定设备组重新发起验收。 */
    public GpuValidationView retest(String cluster, String key) {
        // 手动复测先以当前盘点重新定位分组，配置已变化时拒绝沿用旧标识。
        Map<String, Group> groups = indexed(inventory.current(cluster, clients.getAdminClient(cluster)));
        Group group = groups.get(key);
        if (group == null) {
            throw invalid("GPU 配置已变化，请刷新验收列表");
        }
        // 分组确认后在事务中复查集群并准备复测记录，盘点不占用这段事务。
        GpuValidationRun row = tx.execute(ignored -> {
            requireCluster(cluster);
            return prepare(cluster, group, true);
        });
        return view(group, row);
    }

    /** 根据集群观测结果核对验收记录。 */
    void reconcile(String cluster) {
        KubernetesClient client = clients.getAdminClient(cluster);
        // 本轮选择代表节点和判定 DRA 容量使用同一次盘点，旧快照只提供尝试身份。
        Map<String, Group> groups = indexed(inventory.current(cluster, client));
        Map<String, String> released = new HashMap<>();
        for (GpuValidationRun old : records.work(cluster)) {
            // 每次尝试仍独占一个事务，配置已移出清单时也要继续恢复日志和清理。
            tx.executeWithoutResult(ignored -> advance(client, old.getId(), groups));
            // 在集群锁外复核旧任务是否已释放。没有核实身份与终态时不准启动下一个 Job。
            if (awaitingRelease(old) && confirmedReleased(client, old)) {
                released.put(old.getId(), old.getJobUid());
            }
        }
        if (groups.isEmpty()) {
            return;
        }

        // 持有原集群行锁后重读在途任务，只有本次核实过的尝试和 UID 可以让出执行槽。
        String selected = tx.execute(ignored -> {
            requireCluster(cluster);
            boolean occupied = records.work(cluster).stream().anyMatch(row -> !awaitingRelease(row)
                    || !row.getJobUid().equals(released.get(row.getId())));
            String claim = null;
            for (Group group : groups.values()) {
                // 所有分组仍要创建或复用记录，只有第一条符合条件的记录会被选中。
                GpuValidationRun row = prepare(cluster, group, false);
                if (!occupied && claim == null && group.representative() != null && group.blockedReason() == null
                        && pending(row)) {
                    // 先提交稳定的尝试身份和调度参数，事务结束后才能访问集群创建任务。
                    claim = assign(row, group);
                }
            }
            return claim;
        });
        if (selected != null) {
            // 使用与恢复任务相同的单次尝试行锁，避免多个执行器并发推进。
            tx.executeWithoutResult(ignored -> advance(client, selected, groups));
        }
    }

    /** 只允许待清理、待归档日志两类任务参与释放复核。普通观测异常仍保留执行槽。 */
    private static boolean awaitingRelease(GpuValidationRun row) {
        return has(row.getJobUid()) && (row.isCleanupPending() || pendingLog(row) != null);
    }

    /** 不能因为日志或删除接口故障让已结束的任务长期占用整集群，仍须核对原 UID 及所有所属 Pod。 */
    private boolean confirmedReleased(KubernetesClient client, GpuValidationRun row) {
        GpuValidationJobDTO req = JSON.readValue(row.getRequestJson(), GpuValidationJobDTO.class);
        req.setJobUid(row.getJobUid());
        try {
            return jobs.released(client, req);
        } catch (KubernetesClientException unavailable) {
            log.warn("无法确认 GPU 验收任务已释放，保留执行槽，尝试={}，HTTP={}", row.getId(), unavailable.getCode());
            return false;
        }
    }

    /** 旧记录没有待归档标记时沿用原处理方式，不能把普通的运行中证据当作终态。 */
    private static Result pendingLog(GpuValidationRun row) {
        if (!"RUNNING".equals(row.getStatus()) || !has(row.getRecoveryMessage()) || !has(row.getEvidenceJson())) {
            return null;
        }
        Result previous = JSON.readValue(row.getEvidenceJson(), Result.class);
        return previous.isLogPending() && has(previous.getJobUid()) && previous.getJobUid().equals(row.getJobUid())
                ? previous : null;
    }

    private void requireCluster(String cluster) {
        if (records.lockCluster(cluster) == null) {
            throw invalid("集群未启用或已删除");
        }
    }

    private static boolean pending(GpuValidationRun row) {
        return row.getFinishedAt() == null && ("PENDING".equals(row.getStatus()) || "WAITING".equals(row.getStatus()));
    }

    /** 调用方已持有集群行锁，手动复测和定时扫描在此复用尚未完成的验收尝试。 */
    private GpuValidationRun prepare(String cluster, Group group, boolean manual) {
        GpuValidationRun last = records.latest(cluster, group.groupKey());
        int retries = 0;
        if (last != null) {
            if (manual && (last.isCleanupPending() || ("RUNNING".equals(last.getStatus()) && has(last.getRecoveryMessage())))) {
                throw invalid("原验收任务仍在恢复或清理中，请查看原因后刷新");
            }
            if (pending(last) || "RUNNING".equals(last.getStatus()) || last.isCleanupPending()) {
                return last;
            }
            if (!manual && (!"WAITING".equals(last.getStatus()) || group.representative() == null)) {
                return last;
            }
            // 仅自动重选继承上一次缺卡重试计数，手工复测仍从零开始。
            retries = manual ? 0 : last.getRaceRetries() + 1;
        }
        GpuValidationRun row = new GpuValidationRun();
        row.setId(UUID.randomUUID().toString());
        row.setClusterId(cluster);
        row.setGroupKey(group.groupKey());
        row.setAttempt(last == null ? 1 : last.getAttempt() + 1);
        row.setRaceRetries(retries);
        row.setCreatedAt(System.currentTimeMillis());
        row.setGroupJson(JSON.writeValueAsString(group));
        row.setStatus(group.representative() == null && group.blockedReason() == null ? "WAITING" : "PENDING");
        records.insert(row);
        return row;
    }

    private String assign(GpuValidationRun row, Group group) {
        GpuValidationJobDTO req = new GpuValidationJobDTO();
        req.setClusterId(row.getClusterId());
        req.setAttemptKey(row.getId());
        req.setNodeName(group.representative());
        req.setNodeSelector(group.selector());
        req.setExpectedProduct(group.product());
        req.setResourceKey(group.resourceKey());
        req.setCudaRepository(group.baseline().get("cudaRepository"));
        req.setRuntimeClassName(group.baseline().get("runtimeClassName"));
        String gb = group.baseline().get("nominalGb");
        if (gb != null && !gb.isBlank()) {
            req.setExpectedMemoryGb(Long.valueOf(gb));
        }
        row.setGroupJson(JSON.writeValueAsString(group));
        row.setRepresentative(group.representative());
        row.setRequestJson(JSON.writeValueAsString(req));
        row.setStatus("RUNNING");
        row.setMessage(GpuValidationMessages.NODE_SELECTED);
        records.save(row);
        return row.getId();
    }

    /** 尝试行锁串行化观测与归档。只有此前事务已完成归档，后续轮次才能清理。 */
    private void advance(KubernetesClient client, String id, Map<String, Group> groups) {
        GpuValidationRun row = records.lock(id);
        if (row == null || row.getRequestJson() == null) {
            return;
        }
        try {
            // 持有原尝试行锁推进状态，重启与多实例恢复均使用相同的请求和 UID。
            advanceLocked(client, row, groups);
        } catch (KubernetesClientException unavailable) {
            // 创建或删除请求可能已经被接收，保留原记录重试，只保存 HTTP 状态码。
            log.warn("GPU 验收操作待恢复，尝试={}，HTTP={}", row.getId(), unavailable.getCode());
            row.setRecoveryMessage(GpuValidationMessages.recovery(unavailable.getCode()));
            records.save(row);
        }
    }

    /** 在同一事务内恢复原任务、保存证据或清理已归档对象，三条路径不能相互越过。 */
    private void advanceLocked(KubernetesClient client, GpuValidationRun row, Map<String, Group> groups) {
        // 必须在清除旧恢复提示前读出尚未归档的原始证据。
        Result pending = pendingLog(row);
        row.setRecoveryMessage(null);
        GpuValidationJobDTO req = JSON.readValue(row.getRequestJson(), GpuValidationJobDTO.class);
        req.setJobUid(row.getJobUid());
        if (row.isCleanupPending()) {
            // 只有已提交的归档记录才能触发按 UID 清理，禁止在首次归档时删除。
            req.setArchived(true);
            Result cleanup = jobs.cleanup(client, req);
            if ("CLEANED".equals(cleanup.getStatus()) || "ABSENT".equals(cleanup.getStatus())) {
                row.setCleanupPending(false);
            } else if ("BLOCKED".equals(cleanup.getStatus())) {
                row.setRecoveryMessage(GpuValidationMessages.CLEANUP_BLOCKED);
            }
            records.save(row);
            return;
        }
        if (!"RUNNING".equals(row.getStatus())) {
            return;
        }

        Group group = groups.get(row.getGroupKey());
        boolean matches = group != null && group.nodes().contains(row.getRepresentative());
        // DRA 返回通用分配错误时只认可本轮原节点、原规格的用量，不借用同组其他节点的状态。
        req.setTargetBusy(matches && Objects.equals(group.resourceKey(), req.getResourceKey())
                && Objects.equals(row.getRepresentative(), req.getNodeName()) && group.busyNodes().contains(req.getNodeName()));
        // 日志恢复仍通过原 Job 和 Pod 的身份校验，不能接受同名替换对象的输出。
        req.setExpectedPodUid(pending == null ? null : pending.getPodUid());
        Result result = jobs.observe(client, req);
        if (pending != null && !originalLogAvailable(pending, result)) {
            row.setRecoveryMessage(GpuValidationMessages.LOG_PENDING);
            records.save(row);
            return;
        }
        if ("ABSENT".equals(result.getStatus())) {
            // 仅允许从未绑定过 Job 且选点仍有效的原尝试发起创建。
            result = createIfEligible(client, row, req, group, matches, result);
            if (result == null) {
                return;
            }
        }
        if (row.getJobUid() != null && result.getJobUid() != null && !row.getJobUid().equals(result.getJobUid())) {
            finish(row, null, "BLOCKED", GpuValidationMessages.UID_CHANGED);
            return;
        }
        if (result.getJobUid() != null) {
            row.setJobUid(result.getJobUid());
        }
        if (result.isLogPending()) {
            // 先持久化计算证据和实际 UID。日志读回前保持可恢复状态，不写完成时间或清理标记。
            row.setEvidenceJson(evidence(result));
            row.setMessage(null);
            row.setRecoveryMessage(GpuValidationMessages.LOG_PENDING);
            records.save(row);
            return;
        }
        // 驱动和组成员资格仍按本轮盘点复核，只有完整结果才允许结束本次尝试。
        saveDecision(row, result, group, matches);
    }

    /** 归档补读时既要成功取得日志，也必须确认来自同一个 Job 和 Pod。允许成功读到空字符串。 */
    private static boolean originalLogAvailable(Result pending, Result current) {
        return !current.isLogPending() && current.getLog() != null && pending.getJobUid().equals(current.getJobUid())
                && has(pending.getPodUid()) && pending.getPodUid().equals(current.getPodUid())
                && Objects.equals(pending.getPodName(), current.getPodName());
    }

    /** 原任务消失时按既有选点和拒绝规则处理。已完成状态写入时返回空，不再二次归档。 */
    private Result createIfEligible(KubernetesClient client, GpuValidationRun row, GpuValidationJobDTO req,
                                    Group group, boolean matches, Result absent) {
        if (row.getJobUid() != null || !matches) {
            finish(row, absent, "BLOCKED", GpuValidationMessages.ATTEMPT_MISSING);
            return null;
        }
        if (group.blockedReason() != null || !Objects.equals(group.representative(), req.getNodeName())) {
            finish(row, absent, "WAITING", GpuValidationMessages.RESELECT_NODE);
            return null;
        }
        try {
            // 创建前再次观测，保证同一尝试恢复时不重复创建。
            return jobs.ensure(client, req);
        } catch (DraInventory.ClassConflict conflict) {
            // DeviceClass 冲突发生在 Job 写入前，继续轮询无法恢复。
            log.warn("GPU 验收 DeviceClass 与平台规格冲突，尝试={}", row.getId());
            finish(row, null, "BLOCKED", GpuValidationMessages.CLASS_CONFLICT);
            return null;
        } catch (KubernetesClientException denied) {
            // 只在明确拒绝并确认 Job 不存在时结束尝试，其余异常沿用原身份恢复。
            if (Set.of(400, 401, 403, 422).contains(denied.getCode())
                    && "ABSENT".equals(jobs.observe(client, req).getStatus())) {
                log.warn("GPU 验收创建被拒绝，尝试={}，HTTP={}", row.getId(), denied.getCode());
                // 将已确认未创建 Job 的拒绝转成阻断原因，避免把原始集群响应写入记录。
                finish(row, null, "BLOCKED", GpuValidationMessages.denied(denied.getCode()));
                return null;
            }
            throw denied;
        }
    }

    /** 保留原状态映射。等待调度与运行中只更新本次进度，缺卡交给后续轮次按上限重选。 */
    private void saveDecision(GpuValidationRun row, Result result, Group group, boolean matches) {
        switch (result.getStatus()) {
            case "PASSED" -> {
                // 计算完成期间配置可能发生变化，原节点、镜像和实测驱动必须仍与该配置匹配。
                boolean verified = matches && Objects.equals(row.getRepresentative(), result.getNodeName())
                        && has(result.getGpuUuid()) && has(result.getComputation()) && has(row.getJobUid())
                        && has(result.getImageDigest()) && has(result.getProduct())
                        && sameDriver(group.baseline().get("driverVersion"), result.getDriverVersion());
                finish(row, result, verified ? "PASSED" : "BLOCKED",
                        verified ? result.getReason() : GpuValidationMessages.CONFIG_CHANGED);
            }
            case "FAILED", "BLOCKED" -> finish(row, result, result.getStatus(), result.getReason());
            case "WAITING_GPU" -> finish(row, result, "WAITING", result.getReason());
            case "PENDING", "RUNNING" -> {
                // 尚未结束的尝试只更新限长提示和观测证据，后续轮询仍跟踪同一任务。
                row.setMessage(limit(result.getReason(), 1000));
                row.setEvidenceJson(evidence(result));
                records.save(row);
            }
            default -> throw new IllegalStateException("无法识别验收 Job 状态 " + result.getStatus());
        }
    }

    /** 记录终态与日志，只有已经确认属于本次尝试的 Job 才能进入下一轮清理。 */
    private void finish(GpuValidationRun row, Result result, String status, String message) {
        if ("WAITING".equals(status) && row.getRaceRetries() >= MAX_RACE_RETRIES) {
            status = "BLOCKED";
            message = GpuValidationMessages.RETRIES_EXHAUSTED;
        }
        row.setStatus(status);
        row.setMessage(limit(message, 1000));
        row.setFinishedAt(System.currentTimeMillis());
        if (result != null) {
            row.setLogText(result.getLog());
            row.setEvidenceJson(evidence(result));
        }
        row.setCleanupPending(result != null && has(result.getJobUid()) && Objects.equals(result.getJobUid(),row.getJobUid()));
        records.save(row);
    }

    /** 证据 JSON 与完整日志分列保存，序列化失败也要还原本次观测对象。 */
    private static String evidence(Result result) {
        String logs = result.getLog();
        result.setLog(null);
        try { return JSON.writeValueAsString(result); }
        finally { result.setLog(logs); }
    }

    /** 将验收记录与设备信息组合成展示结果。 */
    static GpuValidationView view(Group g, GpuValidationRun row) {
        GpuValidationView view = new GpuValidationView();
        view.setGroupKey(g.groupKey());
        view.setPool(g.pool());
        view.setScope(g.scope());
        view.setSpecId(g.specId());
        view.setProduct(g.product());
        view.setArchitecture(g.architecture());
        view.setNodes(g.nodes());
        view.setBaseline(g.baseline());
        view.setOfficialSource(g.officialSource());
        view.setOfficialStatus(switch (g.officialStatus()) { case "SUPPORTED" -> "LISTED"; case "NOT_LISTED" -> "UNLISTED"; default -> "UNKNOWN"; });
        view.setDriverVersion(g.baseline().get("driverVersion"));
        view.setOperatorVersion(g.baseline().get("operatorVersion"));
        view.setToolkitVersion(g.baseline().get("toolkitVersion"));
        view.setPluginVersion(g.baseline().get("pluginVersion"));
        if (row != null) {
            view.setId(row.getId());
            view.setAttempt(row.getAttempt());
            view.setRepresentative(row.getRepresentative());
            view.setJobUid(row.getJobUid());
            view.setStatus(row.getStatus());
            // 历史记录可能带有 Kubernetes 原始响应，只展示已知类别及固定提示。
            String message = GpuValidationMessages.visible(row.getMessage());
            String recovery = GpuValidationMessages.visible(row.getRecoveryMessage());
            view.setMessage(message);
            if (has(recovery)) {
                view.setStatus("RUNNING".equals(row.getStatus()) ? "BLOCKED" : row.getStatus());
                view.setMessage((has(message) ? message + "；" : "") + recovery);
            }
            if (row.getFinishedAt() != null) {
                view.setFinishedAt(Instant.ofEpochMilli(row.getFinishedAt()).toString());
            }
            // 已保存的容器结束时间和实测驱动优先于数据库写入时间及盘点基线。
            applyEvidence(view, row.getEvidenceJson());
        }
        if (row == null || pending(row)) {
            view.setStatus(g.blockedReason() != null ? "BLOCKED" : g.representative() == null ? "WAITING" : "PENDING");
            view.setMessage(g.blockedReason() != null ? g.blockedReason()
                    : g.representative() == null ? "等待空闲 GPU" : "等待验收");
        }
        return view;
    }

    /** 历史记录只从证据中提取展示字段，日志始终由单独的归档日志接口读取。 */
    private static void applyEvidence(GpuValidationView view, String json) {
        Result result = json == null ? null : JSON.readValue(json, Result.class);
        // 选点提交后即占用集群执行槽，首次观测可能尚未提交。只有实际运行的容器才展示为运行中。
        if ("RUNNING".equals(view.getStatus()) && (result == null || !"RUNNING".equals(result.getStatus()))) {
            view.setStatus("PENDING");
        }
        if (result == null) {
            return;
        }
        view.setDeviceUuid(result.getGpuUuid());
        view.setActualProduct(result.getProduct());
        view.setImage(result.getImageDigest());
        view.setJobName(result.getJobName());
        if (has(result.getFinishedAt())) {
            view.setFinishedAt(result.getFinishedAt());
        }
        view.setComputation(result.getComputation());
        if (has(result.getDriverVersion())) {
            view.setDriverVersion(result.getDriverVersion());
        }
    }

    private static boolean sameDriver(String expected, String measured) {
        return !has(expected) || (has(measured) && expected.replaceFirst("^v", "").equals(measured.replaceFirst("^v", "")));
    }

    private static boolean has(String s) { return s != null && !s.isBlank(); }
    private static String limit(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0,max); }
    private static CloudPlatformException invalid(String s) { return new CloudPlatformException(EnumResponseType.ERROR,s); }
}

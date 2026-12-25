package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.gpu.GpuValidationGroups.Group;
import com.coding.data.mapper.k8s.GpuValidationMapper;
import com.coding.data.models.k8s.GpuValidationRun;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.DraInventory;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicBoolean;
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
            catch (RuntimeException e) { log.warn("GPU 验收盘点暂不可用，下一轮重试",e); }
            finally { scanning.set(false); }
        });
    }

    void tick() {
        for (String cluster : records.enabledClusters()) {
            try {
                reconcile(cluster);
            } catch (RuntimeException e) {
                log.warn("GPU 验收暂时无法同步集群 {}，下一轮重试", cluster, e);
            }
        }
    }

    private static Map<String,Group> indexed(List<Group> groups) {
        return groups.stream().collect(Collectors.toMap(Group::groupKey, Function.identity(), (a,b) -> a, LinkedHashMap::new));
    }

    /** 查询设备组的验收记录。 */
    public List<GpuValidationView> list(String cluster, String key) {
        if (has(key)) {
            return records.history(cluster,key).stream()
                    .map(r -> view(JSON.readValue(r.getGroupJson(), Group.class), r)).toList();
        }
        return latestViews(cluster, inventory.current(cluster, clients.getAdminClient(cluster)));
    }

    /** A cold/expired snapshot means unknown evidence. Never initiate a scan on behalf of a tenant. */
    List<GpuValidationView> recent(String cluster) {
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
        Map<String, Group> groups = indexed(inventory.current(cluster, clients.getAdminClient(cluster)));
        Group group = groups.get(key);
        if (group == null) {
            throw invalid("GPU 配置已变化，请刷新验收列表");
        }
        GpuValidationRun row = tx.execute(ignored -> {
            requireCluster(cluster);
            return prepare(cluster, group, true);
        });
        return view(group, row);
    }

    /** 根据集群观测结果核对验收记录。 */
    void reconcile(String cluster) {
        KubernetesClient client = clients.getAdminClient(cluster);
        Map<String, Group> groups = indexed(inventory.current(cluster, client));
        // Recover and archive previous attempts even after their configuration has left the inventory.
        HashSet<String> released = new HashSet<String>();
        for (GpuValidationRun old : records.work(cluster)) {
            tx.executeWithoutResult(ignored -> advance(client, old.getId(), groups));
            // A failed DELETE must not reserve a GPU after the Job and all its Pods are terminal.
            // Check outside the cluster lock. New attempts always have distinct IDs.
            if (old.isCleanupPending() && old.getJobUid() != null) {
                GpuValidationJobDTO req = JSON.readValue(old.getRequestJson(), GpuValidationJobDTO.class);
                req.setJobUid(old.getJobUid());
                try {
                    if (jobs.released(client, req)) {
                        released.add(old.getId());
                    }
                } catch (KubernetesClientException unavailable) {
                    log.warn("暂时无法确认验收任务 {} 已释放，保留执行槽", old.getId(), unavailable);
                }
            }
        }
        if (groups.isEmpty()) {
            return;
        }

        // At most one GPU Job per cluster. Commit its stable identity and exact selection before any API write.
        String selected = tx.execute(ignored -> {
            requireCluster(cluster);
            boolean occupied = records.work(cluster).stream()
                    .anyMatch(row -> !row.isCleanupPending() || !released.contains(row.getId()));
            String claim = null;
            for (Group group : groups.values()) {
                GpuValidationRun row = prepare(cluster, group, false);
                if (!occupied && claim == null && group.representative() != null && group.blockedReason() == null
                        && pending(row)) {
                    claim = assign(row, group);
                }
            }
            return claim;
        });
        if (selected != null) {
            tx.executeWithoutResult(ignored -> advance(client, selected, groups));
        }
    }

    private void requireCluster(String cluster) {
        if (records.lockCluster(cluster) == null) {
            throw invalid("集群未启用或已删除");
        }
    }

    private static boolean pending(GpuValidationRun row) {
        return row.getFinishedAt() == null && ("PENDING".equals(row.getStatus()) || "WAITING".equals(row.getStatus()));
    }

    /** Caller holds the cluster row lock. Retries and scheduled scans share this deduplication point. */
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
            if (!manual) {
                if (!"WAITING".equals(last.getStatus()) || group.representative() == null) {
                    return last;
                }
                retries = last.getRaceRetries() + 1;
            }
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
        row.setMessage("已选定测试节点，等待调度验收任务。");
        records.save(row);
        return row.getId();
    }

    /** The attempt lock serializes observation/archival; cleanup is only eligible in a later transaction. */
    private void advance(KubernetesClient client, String id, Map<String,Group> groups) {
        GpuValidationRun row = records.lock(id);
        if (row == null || row.getRequestJson() == null) {
            return;
        }
        try {
            advanceLocked(client, row, groups);
        } catch (KubernetesClientException unavailable) {
            // The API may already have accepted a create/delete. Retain identity and observe again.
            row.setRecoveryMessage(limit("Kubernetes 操作待恢复（" + unavailable.getCode() + "）：" + unavailable.getMessage(),1000));
            records.save(row);
        }
    }

    /**
     * 在锁保护下推进单次验收状态。
     *
     * @param client 访问目标集群的客户端
     */
    private void advanceLocked(KubernetesClient client, GpuValidationRun row, Map<String,Group> groups) {
        row.setRecoveryMessage(null);
        GpuValidationJobDTO req = JSON.readValue(row.getRequestJson(), GpuValidationJobDTO.class);
        req.setJobUid(row.getJobUid());
        if (row.isCleanupPending()) {
            req.setArchived(true);
            Result cleanup = jobs.cleanup(client, req);
            if ("CLEANED".equals(cleanup.getStatus()) || "ABSENT".equals(cleanup.getStatus())) {
                row.setCleanupPending(false);
            } else if ("BLOCKED".equals(cleanup.getStatus())) {
                row.setRecoveryMessage(limit("Job 清理受阻：" + cleanup.getReason(),1000));
            }
            records.save(row);
            return;
        }
        if (!"RUNNING".equals(row.getStatus())) {
            return;
        }
        Group group = groups.get(row.getGroupKey());
        Result result = jobs.observe(client, req);
        boolean matches = group != null && group.nodes().contains(row.getRepresentative());
        if ("ABSENT".equals(result.getStatus())) {
            if (row.getJobUid() != null || !matches) {
                finish(row, result, "BLOCKED", "原 Job 或选定配置已消失，请核对记录后重新验收");
                return;
            }
            if (group.blockedReason() != null || !Objects.equals(group.representative(), req.getNodeName())) {
                finish(row, result, "WAITING", "原测试节点已不可用，正在重新选择节点。");
                return;
            }
            try {
                result = jobs.ensure(client, req);
            } catch (DraInventory.ClassConflict conflict) {
                // ensureClass runs before any Job write. This conflict cannot recover by polling the Job.
                finish(row, null, "BLOCKED", conflict.getMessage());
                return;
            } catch (KubernetesClientException denied) {
                if (Set.of(400,401,403,422).contains(denied.getCode())
                        && "ABSENT".equals(jobs.observe(client, req).getStatus())) {
                    finish(row, null, "BLOCKED", "Kubernetes 拒绝创建验收 Job（" + denied.getCode() + "）：" + denied.getMessage());
                    return;
                }
                throw denied;
            }
        }
        if (row.getJobUid() != null && result.getJobUid() != null && !row.getJobUid().equals(result.getJobUid())) {
            finish(row, null, "BLOCKED", "Job UID 已变更，已保留原记录");
            return;
        }
        if (result.getJobUid() != null) {
            row.setJobUid(result.getJobUid());
        }
        switch (result.getStatus()) {
            case "PASSED" -> {
                boolean verified = matches && Objects.equals(row.getRepresentative(), result.getNodeName())
                        && has(result.getGpuUuid()) && has(result.getComputation()) && has(row.getJobUid())
                        && has(result.getImageDigest()) && has(result.getProduct())
                        && sameDriver(group.baseline().get("driverVersion"), result.getDriverVersion());
                finish(row, result, verified ? "PASSED" : "BLOCKED", verified ? result.getReason() : "测试节点的配置发生变化，或缺少完整的计算结果。");
            }
            case "FAILED", "BLOCKED" -> finish(row, result, result.getStatus(), result.getReason());
            case "WAITING_GPU" -> finish(row, result, "WAITING", result.getReason());
            case "PENDING", "RUNNING" -> {
                row.setMessage(limit(result.getReason(), 1000));
                row.setEvidenceJson(evidence(result));
                records.save(row);
            }
            default -> throw new IllegalStateException("无法识别验收 Job 状态 " + result.getStatus());
        }
    }

    private void finish(GpuValidationRun row, Result result, String status, String message) {
        if ("WAITING".equals(status) && row.getRaceRetries() >= MAX_RACE_RETRIES) {
            status = "BLOCKED";
            message = "多次选择测试节点时，节点状态或空闲 GPU 数量发生变化。请稍后重新验收。";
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
            view.setMessage(row.getMessage());
            if (has(row.getRecoveryMessage())) {
                if ("RUNNING".equals(row.getStatus())) {
                    view.setStatus("BLOCKED");
                }
                view.setMessage((has(row.getMessage()) ? row.getMessage() + "；" : "") + row.getRecoveryMessage());
            }
            if (row.getFinishedAt() != null) {
                view.setFinishedAt(Instant.ofEpochMilli(row.getFinishedAt()).toString());
            }
            if (row.getEvidenceJson() != null) {
                Result r = JSON.readValue(row.getEvidenceJson(), Result.class);
                view.setDeviceUuid(r.getGpuUuid());
                view.setActualProduct(r.getProduct());
                view.setImage(r.getImageDigest());
                view.setJobName(r.getJobName());
                if (has(r.getFinishedAt())) {
                    view.setFinishedAt(r.getFinishedAt());
                }
                view.setComputation(r.getComputation());
                if (has(r.getDriverVersion())) {
                    view.setDriverVersion(r.getDriverVersion());
                }
            }
        }
        if (row == null || pending(row)) {
            view.setStatus(g.blockedReason() != null ? "BLOCKED" : g.representative() == null ? "WAITING" : "PENDING");
            view.setMessage(g.blockedReason() != null ? g.blockedReason()
                    : g.representative() == null ? "等待空闲 GPU" : "等待验收");
        }
        return view;
    }

    private static boolean sameDriver(String expected, String measured) {
        return !has(expected) || (has(measured) && expected.replaceFirst("^v", "").equals(measured.replaceFirst("^v", "")));
    }

    private static boolean has(String s) { return s != null && !s.isBlank(); }
    private static String limit(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0,max); }
    private static CloudPlatformException invalid(String s) { return new CloudPlatformException(EnumResponseType.ERROR,s); }
}

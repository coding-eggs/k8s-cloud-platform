package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.data.mapper.system.WorkerExpansionMapper;
import com.coding.data.models.system.WorkerRegistration;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.WorkerExpansionObservation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 管理工作节点扩容任务，支持创建、复查、取消和状态核对。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class WorkerExpansionService {
    private static final long WAIT = Duration.ofHours(2).toMillis();
    private static final Pattern LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern SSH_USER = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_.-]{0,63}");
    private final WorkerExpansionMapper mapper;
    private final KubernetesClientFactory clients;
    private final TransactionTemplate tx;

    /** 创建工作节点扩容任务。 */
    public List<WorkerExpansion.Status> create(WorkerExpansion.Request request) {
        List<WorkerExpansion.Host> hosts = request.workers();
        if (hosts == null || hosts.isEmpty() || hosts.size() > 100) {
            throw invalid("请登记 1 至 100 个节点");
        }
        Set<String> names = new HashSet<>(), ips = new HashSet<>();
        for (WorkerExpansion.Host host : hosts) {
            if (host == null || !validName(host.name()) || !validIp(host.ip()) || host.sshUser() == null ||
                    !SSH_USER.matcher(host.sshUser()).matches() || host.sshPort() < 1 || host.sshPort() > 65535) {
                throw invalid("请检查节点名称、IPv4 地址、SSH 用户和端口");
            }
            if (!names.add(host.name()) || !ips.add(host.ip())) {
                throw invalid("本批次有重复的名称或地址");
            }
        }
        long startedAt = System.currentTimeMillis();
        // 登记前读取集群身份和已有节点，拒绝名称或内部地址已被占用的主机。
        WorkerExpansion.Observation observed =
                WorkerExpansionObservation.read(clients.getAdminClient(request.clusterId()));
        if (observed.nodes().stream().anyMatch(n -> names.contains(n.name()) || n.internalIps().stream().anyMatch(ips::contains))) {
            throw invalid("已有集群节点占用登记的名称或地址");
        }
        WorkerRegistration job = new WorkerRegistration();
        job.setJobId(UUID.randomUUID().toString());
        job.setClusterId(request.clusterId());
        job.setClusterUid(observed.clusterUid());
        job.setStartedAt(startedAt);
        job.setDeadline(startedAt + WAIT);
        // 保存登记时已存在的节点 UID，后续即使同名也不能算作新加入的节点。
        job.setBaselineUids(observed.nodes().stream().map(WorkerExpansion.Observed::uid).collect(Collectors.joining(",")));
        try {
            // 任务和本批主机在同一事务登记，任一主机占用冲突时整批回滚。
            return tx.execute(ignored -> {
                mapper.addJob(job);
                for (WorkerExpansion.Host host : hosts.stream().sorted(Comparator.comparing(WorkerExpansion.Host::name)).toList()) {
                    WorkerRegistration row = new WorkerRegistration();
                    row.setJobId(job.getJobId());
                    row.setClusterUid(job.getClusterUid());
                    row.setName(host.name());
                    row.setIp(host.ip());
                    row.setSshUser(host.sshUser());
                    row.setSshPort(host.sshPort());
                    mapper.addHost(row);
                }
                // 从刚写入的任务明细构建返回状态，此时尚未重新观测节点。
                return statuses(mapper.workers(job.getJobId()));
            });
        } catch (DuplicateKeyException ex) {
            throw invalid("其他登记已占用此节点名称或地址，请查看跟踪记录");
        }
    }

    /**
     * 查询集群的工作节点扩容记录。
     *
     * @param clusterId 目标集群标识
     */
    public List<WorkerExpansion.Status> list(String clusterId) {
        // 列表展示上次记录的状态，读取历史时不触发集群观测。
        return statuses(mapper.history(clusterId));
    }

    /** 重新检查扩容节点的注册状态。 */
    @Transactional
    public List<WorkerExpansion.Status> recheck(WorkerExpansion.Target target) {
        WorkerRegistration job = requireJob(target);
        job.setDeadline(System.currentTimeMillis() + WAIT);
        // 手动复查延长等待窗口，允许重新检查超时节点，已就绪和已取消的节点仍跳过。
        observe(job, true);
        // 观测可能更新多个节点，回读本次任务的完整明细再返回。
        return statuses(mapper.workers(job.getJobId()));
    }

    /** 取消扩容任务中尚未完成的节点注册。 */
    @Transactional
    public List<WorkerExpansion.Status> cancel(WorkerExpansion.Target target) {
        WorkerRegistration job = requireJob(target);
        for (WorkerRegistration row : mapper.workers(job.getJobId())) {
            if (terminal(row)) {
                continue;
            }
            row.setPhase("CANCELLED");
            mapper.updateHost(row);
        }
        // 回读全部明细，已就绪的节点保留原状态，其余被取消的节点停止跟踪。
        return statuses(mapper.workers(job.getJobId()));
    }

    private WorkerRegistration requireJob(WorkerExpansion.Target target) {
        // 加锁后还要比对集群标识，不能仅凭任务 ID 操作其他集群的登记记录。
        WorkerRegistration job = mapper.lockJob(target.jobId());
        if (job == null || !job.getClusterId().equals(target.clusterId())) {
            throw invalid("此集群没有该登记记录");
        }
        return job;
    }

    /** 将扩容记录与集群中的工作节点状态进行核对。 */
    @Scheduled(fixedDelayString = "${platform.worker-expansion.interval-ms:30000}")
    public void reconcile() {
        long before = System.currentTimeMillis() - 15000;
        for (String id : mapper.due(before)) {
            try {
                tx.executeWithoutResult(ignored -> {
                    // 候选任务可能已被其他实例检查，取锁后按原截止时间复核是否仍需观测。
                    WorkerRegistration job = mapper.lockJob(id);
                    if (job != null && job.getCheckedAt() < before) {
                        observe(job, false);
                    }
                });
            } catch (RuntimeException ex) {
                log.warn("工作节点观测待重试 job={}", id, FailureDiagnostics.diagnostic(ex));
            }
        }
    }

    /** 采集工作节点的实际扩容进度。 */
    private void observe(WorkerRegistration job, boolean recheck) {
        List<WorkerRegistration> rows = mapper.workers(job.getJobId()).stream()
                .filter(r -> !terminal(r) && (recheck || !"TIMEOUT".equals(r.getPhase()))).toList();
        if (rows.isEmpty()) {
            return;
        }
        Map<String, WorkerExpansion.Observed> observed = Map.of();
        try {
            // 先比对登记时保存的集群 UID，身份发生变化时不使用该快照推断节点状态。
            WorkerExpansion.Observation snapshot =
                    WorkerExpansionObservation.read(clients.getAdminClient(job.getClusterId()));
            if (!snapshot.clusterUid().equals(job.getClusterUid())) {
                throw invalid("集群身份已变更");
            }
            observed = snapshot.nodes().stream().collect(Collectors.toMap(WorkerExpansion.Observed::name, Function.identity()));
            job.setError(null);
        } catch (RuntimeException ex) {
            // Kubernetes 异常原文可能带请求地址或凭据描述。前台只回错误类型与安全原因。
            job.setError(ex instanceof CloudPlatformException e && "集群身份已变更".equals(e.getMsg())
                    ? e.getMsg() : "无法读取集群节点或 kube-system 身份（" + ex.getClass().getSimpleName() + "）");
            log.warn("工作节点观测失败 job={}", job.getJobId(), FailureDiagnostics.diagnostic(ex));
        }
        long now = System.currentTimeMillis();
        Set<String> baseline = new HashSet<>(Arrays.asList(job.getBaselineUids().split(",")));
        for (WorkerRegistration row : rows) {
            WorkerExpansion.Observed node = observed.get(row.getName());
            String next = job.getError() == null ? phase(row, node, baseline) : row.getPhase();
            if (recheck && "TIMEOUT".equals(next)) {
                next = "WAITING";
            }
            if (!"READY".equals(next) && now >= job.getDeadline()) {
                next = "TIMEOUT";
            }
            row.setPhase(next);
            if ("READY".equals(next)) {
                row.setNodeUid(node.uid());
            }
            mapper.updateHost(row);
        }
        job.setCheckedAt(now);
        mapper.checked(job);
    }

    static String phase(WorkerRegistration worker, WorkerExpansion.Observed node, Set<String> baseline) {
        // Kubernetes creationTimestamp 的精度为秒；同秒的旧对象由登记时采集的 UID 基线排除。
        if (node == null || !worker.getName().equals(node.name()) || node.uid() == null || node.uid().isBlank() ||
                baseline.contains(node.uid()) || node.createdAt() / 1000 < worker.getStartedAt() / 1000 ||
                !node.internalIps().contains(worker.getIp())) {
            return "WAITING";
        }
        return node.ready() ? "READY" : "REGISTERED";
    }

    private static boolean terminal(WorkerRegistration row) {
        return "READY".equals(row.getPhase()) || "CANCELLED".equals(row.getPhase());
    }

    private static List<WorkerExpansion.Status> statuses(List<WorkerRegistration> rows) {
        return rows.stream().map(r -> new WorkerExpansion.Status(r.getJobId(), r.getClusterId(), r.getClusterUid(),
                r.getStartedAt(), r.getCheckedAt(), r.getError(), new WorkerExpansion.Host(r.getName(), r.getIp(),
                r.getSshUser(), r.getSshPort()), r.getPhase(), r.getNodeUid())).toList();
    }

    static boolean validName(String name) {
        return name != null && name.length() <= 253 && Arrays.stream(name.split("\\.", -1)).allMatch(p -> LABEL.matcher(p).matches())
                && !Set.of("all", "ungrouped", "localhost").contains(name) && !validIp(name);
    }

    static boolean validIp(String ip) {
        if (ip == null) {
            return false;
        }
        String[] parts = ip.split("\\.", -1);
        return parts.length == 4 && Arrays.stream(parts).allMatch(p -> p.matches("0|[1-9][0-9]{0,2}") && Integer.parseInt(p) <= 255);
    }

    private static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, message);
    }
}

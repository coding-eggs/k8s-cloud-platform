package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.AbnormalPodDTO;
import com.coding.common.models.k8s.dto.ClusterAggregateDTO;
import com.coding.common.models.k8s.dto.ClusterTotalDTO;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.NodeHealthDTO;
import com.coding.common.models.k8s.dto.ClusterEnvironment;
import com.coding.common.models.k8s.dto.ResourceCapacityDTO;
import com.coding.common.models.k8s.dto.StorageStatDTO;
import com.coding.common.models.k8s.dto.UnhealthyWorkloadDTO;
import com.coding.k8score.util.QuantityUtil;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerStateTerminated;
import io.fabric8.kubernetes.api.model.ContainerStateWaiting;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.NodeSystemInfo;
import io.fabric8.kubernetes.api.model.PersistentVolume;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.api.model.ResourceQuotaStatus;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.VersionInfo;
import lombok.extern.slf4j.Slf4j;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 集群级资源聚合（集群概览页的数据面）。{@link CoreV1NodeOperations#listPodStats()} 的兄弟，同一条范式：
 * <b>{@code .inAnyNamespace()} 一次 pass + 内存聚合 → typed DTO</b>，所有 K8s 语义收在 k8s-core，
 * k8s-server 只做边界透传、platform-api 只做展示规则。
 *
 * <h2>为什么要一次 pass，而不是按需查</h2>
 * 「总量 / per-ns 明细 / 异常 Pod / 节点健康 / 存储」看着是五件事，其实是<i>同一份内存数据的五个切面</i>：
 * 一次把对象列到手，剩下的都是 {@code Map} 归并。反过来做（每段一个端点、或每命名空间一次 list）
 * 会让 API 调用次数随命名空间数量线性增长 —— 大集群上是 O(ns) 次 round trip。故本类的
 * {@link #aggregate()} 固定 <b>10 次 list</b>（pods、3 种 workload、services、quotas、PVC、PV、nodes、namespaces），
 * <b>与命名空间数量无关</b>；这条约束有单测盯着（{@code ClusterAggregationOperationsTest}）。
 *
 * <h2>为什么这份聚合留在适配器侧（2026-10-10 与用户确认，有意为之）</h2>
 * 本仓库的立场是「k8s-server = 适配器，唯一的业务是 RBAC 边界隔离」；按那条立场，"平台的概览视图"本该在
 * platform-api。这里有意留在适配器侧，理由<b>只有规模这一条</b>：它要读取全量资源（大集群上是几十万对象），
 * 搬上去就得把全量 DTO 搬过 api↔k8s-server 那一跳 —— {@code K8sServerGateway} 会把整个响应体缓冲成 String，
 * k8s-server 还要为每个对象跑一遍 converter；而在这里直接读 fabric8 对象、回一个 <b>几 KB</b> 的
 * {@link ClusterAggregateDTO}。而且 api 侧当时并不具备所需的跨命名空间出口（见下）。
 * <p><b>换句话说：留在这儿的不是策略，是「读一次集群状态并汇总」这件事本身。</b>
 * 配套的判据边界（新增代码时守这条）：<b>任何引用租户 / 分配表 / 权限模板 / 产品命名约定 / 产品阈值的逻辑
 * 都不许进本类</b> —— 那些属 platform-api（如：哪些段进首屏、TTL、降级、能力 flag、Top-N、给谁看）。
 * <p>反方意见与何时该改判：若目标集群规模在几千 Pod 量级，把全量对象搬过这一跳只是几 MB，
 * 那时"聚合归业务侧、适配器只剩薄 CRUD"更划算。届时需要的改动见
 * {@code docs/development/backend-layering.md} §5.1（需为 workloads / services / resourcequotas / PVC
 * 各补一个 {@code listAll} 覆写 + 对应权限行）。
 *
 * <h2>性能与降级</h2>
 * 10 次全量 list 在大集群上不便宜，故结果在 platform-api 侧有短 TTL 缓存（45s，同 B7 CalicoService），
 * 且 per-ns 明细是懒加载（概览首屏只吃总量段）。<b>本类不吞异常</b>：任一次 list 失败即整体抛错 ——
 * 半个快照比没有快照更危险（「0 个 Pending PVC」与「读不到 PVC」在运维上是相反结论），
 * 降级由调用方整段做成 null。
 *
 * <h2>口径（与用户敲定，勿各处重写）</h2>
 * <ul>
 *   <li><b>allocated</b> = Σ {@code pod.spec.containers[].resources.requests}（只算应用容器，与
 *       {@link CoreV1NodeOperations#aggregate(List)} 同口径 —— 节点页的「请求分配率」与本页要对得上；
 *       init 容器按 K8s 调度语义取 max 而非求和，此处有意不引入第二套算法）。</li>
 *   <li><b>异常 Pod</b>：{@code phase ∈ {Pending, Failed, Unknown}}，或任一容器（含 init）waiting ∈
 *       {CrashLoopBackOff, ImagePullBackOff, ErrImagePull} / terminated ∈ {OOMKilled, Error}；
 *       命中多个时取最严重的那个作 reason（{@link #abnormalReason(Pod)}）。</li>
 *   <li><b>Ready</b>：{@code conditions[type=Ready].status == "True"}；缺失/Unknown 一律算未 Ready。</li>
 *   <li><b>单位</b>：cpu=核、memory=字节，{@link BigDecimal} 基础单位，Quantity 走 {@link QuantityUtil}。</li>
 * </ul>
 */
@Slf4j
public class ClusterAggregationOperations {

    /**
     * 异常 Pod 明细封顶：首屏要回答的是「现在该处理什么」，不是全量审计。
     * 完整条数另外给（{@link ClusterAggregateDTO#getAbnormalPodTotal()}），UI 提示「仅显示前 N 条」。
     */
    static final int ABNORMAL_POD_CAP = 200;

    /** 不健康工作负载明细封顶：同上（同一个意图：首屏给「该看什么」）。 */
    static final int UNHEALTHY_WORKLOAD_CAP = 200;

    /** 慢聚合告警阈值（毫秒），见 {@link #warnIfSlow}。 */
    private static final long SLOW_AGGREGATE_MILLIS = 5_000;

    /** 工作负载 kind（K8s 原生 PascalCase，与 pod owner 的写法一致） */
    private static final String KIND_DEPLOYMENT = "Deployment";
    private static final String KIND_STATEFULSET = "StatefulSet";

    private static final String READY = "Ready";

    /** 节点 pressure 条件类型（status=True 即命中） */
    private static final List<String> PRESSURE_TYPES = List.of("MemoryPressure", "DiskPressure", "PIDPressure");

    /** ResourceQuota 里 CPU / 内存对应的 key —— 与平台配额编辑器的口径同一对（见 CoreV1ResourceQuotaConverter） */
    private static final String QUOTA_CPU = "requests.cpu";
    private static final String QUOTA_MEMORY = "requests.memory";
    /** limits 配额（同样可在平台配额编辑器里设）：约束 limits 之和，单独成列，不与 requests 配额混 */
    private static final String QUOTA_LIMIT_CPU = "limits.cpu";
    private static final String QUOTA_LIMIT_MEMORY = "limits.memory";

    private final KubernetesClient client;

    /** 主动探测只读取版本和节点，避免为保存登记信息遍历全群 Pod 和存储。 */
    public ClusterEnvironment environment() {
        String runtimes = null;
        try {
            runtimes = runtimeTypes(client.nodes().list().getItems());
        } catch (RuntimeException unavailable) {
            log.debug("未能读取节点运行时，异常类型={}", unavailable.getClass().getSimpleName());
        }
        return new ClusterEnvironment(serverVersion(), runtimes);
    }

    private String serverVersion() {
        try {
            VersionInfo version = client.getKubernetesVersion();
            return version == null ? null : version.getGitVersion();
        } catch (RuntimeException unavailable) {
            log.debug("未能读取 API Server 版本，异常类型={}", unavailable.getClass().getSimpleName());
            return null;
        }
    }

    static String runtimeTypes(List<Node> nodes) {
        TreeSet<String> types = new TreeSet<String>();
        for (Node node : orEmpty(nodes)) {
            NodeSystemInfo info = node.getStatus() == null ? null : node.getStatus().getNodeInfo();
            String runtime = info == null ? null : info.getContainerRuntimeVersion();
            // 缺少节点信息时不能把混合集群误存为单一运行时。
            if (runtime == null || !runtime.matches("[a-zA-Z0-9._-]+://.+")) {
                return null;
            }
            types.add(runtime.substring(0, runtime.indexOf(':')));
        }
        return types.isEmpty() ? null : String.join("、", types);
    }

    public ClusterAggregationOperations(KubernetesClient client) {
        this.client = client;
    }

    /**
     * 全集群聚合。固定 10 次 list（见类注释），与命名空间数量无关。
     * <p>admin client（cluster-admin kubeconfig）下 {@code .inAnyNamespace()} 可读全部命名空间，
     * 含 kube-system 等非租户命名空间 —— 这是集群级概览要的视野。
     */
    public ClusterAggregateDTO aggregate() {
        // 资源清单用于计算用量，命名空间名单另查一次，覆盖尚未部署资源的空间。
        ClusterObjects objects = new ClusterObjects(
                client.pods().inAnyNamespace().list().getItems(),
                client.apps().deployments().inAnyNamespace().list().getItems(),
                client.apps().statefulSets().inAnyNamespace().list().getItems(),
                client.apps().daemonSets().inAnyNamespace().list().getItems(),
                client.services().inAnyNamespace().list().getItems(),
                client.resourceQuotas().inAnyNamespace().list().getItems(),
                client.persistentVolumeClaims().inAnyNamespace().list().getItems(),
                client.persistentVolumes().list().getItems(),
                client.nodes().list().getItems());
        List<Namespace> namespaces = client.namespaces().list().getItems();
        long start = System.nanoTime();
        long now = Instant.now().getEpochSecond();
        // 两份清单分次读取，保留已采样的资源，只给尚无资源的命名空间补零。
        Map<String, NamespaceSnapshotDTO> byNs = namespaceSnapshots(objects, now);
        for (Namespace namespace : namespaces) {
            String name = namespace.getMetadata().getName();
            if (name == null || name.isBlank()) {
                throw new IllegalStateException("集群返回了无名称的命名空间");
            }
            // 只为未出现在资源样本里的空间补零，空快照沿用本次采样时间并换算为毫秒。
            byNs.computeIfAbsent(name, key -> NamespaceStatOperations.emptySnapshot(key, now * 1000L));
        }
        // 总量、明细和缓存切片共用按名称排序的完整名单。
        ClusterAggregateDTO out = assemble(objects, byNs);
        // 版本读取失败时保留资源汇总，版本字段留空。
        out.setServerVersion(serverVersion());
        // 计时从资源清单读取结束后开始，包含汇总和版本查询，不含前面的列表请求。
        warnIfSlow(objects, (System.nanoTime() - start) / 1_000_000);
        return out;
    }

    /**
     * 聚合和版本查询耗时达到阈值时，记录本批各类资源数量。计时不包括读取资源清单的时间。
     */
    private static void warnIfSlow(ClusterObjects o, long millis) {
        if (millis < SLOW_AGGREGATE_MILLIS) {
            return;
        }
        log.warn("集群资源聚合耗时 {} ms（pods={} deployments={} statefulsets={} daemonsets={} services={} "
                        + "resourcequotas={} pvcs={} pvs={} nodes={}）",
                millis, orEmpty(o.pods()).size(), orEmpty(o.deployments()).size(), orEmpty(o.statefulSets()).size(),
                orEmpty(o.daemonSets()).size(), orEmpty(o.services()).size(), orEmpty(o.quotas()).size(),
                orEmpty(o.pvcs()).size(), orEmpty(o.pvs()).size(), orEmpty(o.nodes()).size());
    }

    /**
     * 包内可见：一次 pass 的原始对象快照，单测直接构造，不依赖 client。
     *
     * @param pods Pod 列表
     * @param deployments Deployment 列表
     * @param statefulSets StatefulSet 列表
     * @param daemonSets DaemonSet 列表
     * @param services Service 列表
     * @param quotas 资源配额列表
     * @param pvcs 持久卷声明列表
     * @param pvs 持久卷列表
     * @param nodes 节点列表
     */
    record ClusterObjects(List<Pod> pods,
                          List<Deployment> deployments,
                          List<StatefulSet> statefulSets,
                          List<DaemonSet> daemonSets,
                          List<Service> services,
                          List<ResourceQuota> quotas,
                          List<PersistentVolumeClaim> pvcs,
                          List<PersistentVolume> pvs,
                          List<Node> nodes) {
    }

    /** 对已有的资源列表做纯内存计算，未提供命名空间名单时只统计资源所在空间。 */
    static ClusterAggregateDTO aggregate(ClusterObjects objects, long nowEpochSecond) {
        // 以资源所在命名空间生成切片，再从同一批切片汇总明细和总量。
        return assemble(objects, namespaceSnapshots(objects, nowEpochSecond));
    }

    /** 从同一份切片生成总量和明细。异常计数按全量累加，异常名单合并后再做全局排序与截断。 */
    private static ClusterAggregateDTO assemble(ClusterObjects objects, Map<String, NamespaceSnapshotDTO> byNs) {
        List<NamespaceStatDTO> rows = byNs.values().stream().map(NamespaceSnapshotDTO::getStat).toList();

        // ---- nodes：健康投影 + allocatable 合计（cluster-scoped，1 次 list）----
        List<NodeHealthDTO> nodeHealth = new ArrayList<>();
        BigDecimal cpuAllocatable = BigDecimal.ZERO;
        BigDecimal memAllocatable = BigDecimal.ZERO;
        for (Node node : orEmpty(objects.nodes())) {
            nodeHealth.add(healthOf(node));
            // 逐节点累计可分配的 CPU 和内存，容量缺失时不以物理总量代替。
            cpuAllocatable = add(cpuAllocatable, allocatableOf(node, "cpu"));
            memAllocatable = add(memAllocatable, allocatableOf(node, "memory"));
        }
        nodeHealth.sort(Comparator.comparing(NodeHealthDTO::getName, Comparator.nullsLast(Comparator.naturalOrder())));

        ResourceCapacityDTO nodeCapacity = new ResourceCapacityDTO();
        nodeCapacity.setCpuAllocatable(cpuAllocatable);
        nodeCapacity.setMemoryAllocatable(memAllocatable);

        // ---- PV：容量（total vs bound）+ PVC 状态归类 ----
        StorageStatDTO storage = new StorageStatDTO();
        BigDecimal pvCapacity = BigDecimal.ZERO;
        BigDecimal pvBound = BigDecimal.ZERO;
        for (PersistentVolume pv : orEmpty(objects.pvs())) {
            storage.setPvCount(storage.getPvCount() + 1);
            BigDecimal cap = capacityOf(pv);
            pvCapacity = add(pvCapacity, cap);
            if ("Bound".equalsIgnoreCase(phaseOf(pv))) {
                pvBound = add(pvBound, cap);
            }
        }
        int pvcBound = 0;
        int pvcPending = 0;
        int pvcLost = 0;
        for (PersistentVolumeClaim pvc : orEmpty(objects.pvcs())) {
            String phase = phaseOf(pvc);
            if ("Bound".equalsIgnoreCase(phase)) {
                pvcBound++;
            } else if ("Pending".equalsIgnoreCase(phase)) {
                pvcPending++;
            } else if ("Lost".equalsIgnoreCase(phase)) {
                pvcLost++;
            }
        }
        storage.setPvCapacityBytes(pvCapacity);
        storage.setPvBoundBytes(pvBound);
        storage.setPvcBound(pvcBound);
        storage.setPvcPending(pvcPending);
        storage.setPvcLost(pvcLost);

        // ---- 全局异常/不健康 = 各切片合并后沿用既有排序 + 封顶（计数/分组则切片求和）----
        List<AbnormalPodDTO> abnormal =
                byNs.values().stream().flatMap(s -> s.getAbnormalPods().stream()).toList();
        List<UnhealthyWorkloadDTO> unhealthy =
                byNs.values().stream().flatMap(s -> s.getUnhealthyWorkloads().stream()).toList();

        ClusterAggregateDTO out = new ClusterAggregateDTO();
        out.setNamespaces(rows);
        // per-ns 真值（计数全量、名单各自封顶）挂上 wire —— 平台侧据此写 ns: 键；TreeMap 已按 ns 升序
        out.setNamespaceSnapshots(new ArrayList<>(byNs.values()));
        out.setTotal(totalOf(rows, storage));
        out.setAbnormalPods(sortAndCap(abnormal));
        out.setAbnormalPodTotal(byNs.values().stream().mapToInt(NamespaceSnapshotDTO::getAbnormalPodCount).sum());
        out.setAbnormalPodReasonCounts(mergeReasonCounts(byNs.values()));
        out.setUnhealthyWorkloads(sortAndCapWorkloads(unhealthy));
        out.setUnhealthyWorkloadTotal(byNs.values().stream().mapToInt(NamespaceSnapshotDTO::getUnhealthyWorkloadCount).sum());
        out.setNodeHealth(nodeHealth);
        out.setContainerRuntime(runtimeTypes(objects.nodes()));
        out.setNodeCapacity(nodeCapacity);
        out.setStorage(storage);
        return out;
    }

    /**
     * 按命名空间切片：一个 ns 一份，含它自己的行/异常/不健康（{@link TreeMap} = 按 ns 升序）。
     * <p>这是「由 K8s 对象算出一行」的<b>唯一装配处</b>：全局聚合（{@link #aggregate}）与单命名空间采样
     * 都走这里，故两条采样路径不会漂移。空对象集 → 空 Map（无 ns 键，不凭空造 ns）。
     */
    public static Map<String, NamespaceSnapshotDTO> namespaceSnapshots(ClusterObjects objects, long nowEpochSecond) {
        // 各类资源独立按命名空间分组，后续取键的并集，不能只从 Pod 推断空间名单。
        Map<String, List<Pod>> podsByNs = groupByNamespace(objects.pods());
        Map<String, List<Deployment>> depByNs = groupByNamespace(objects.deployments());
        Map<String, List<StatefulSet>> stsByNs = groupByNamespace(objects.statefulSets());
        Map<String, List<DaemonSet>> dsByNs = groupByNamespace(objects.daemonSets());
        Map<String, List<Service>> svcByNs = groupByNamespace(objects.services());
        Map<String, List<ResourceQuota>> quotaByNs = groupByNamespace(objects.quotas());
        Map<String, List<PersistentVolumeClaim>> pvcByNs = groupByNamespace(objects.pvcs());

        Map<String, List<UnhealthyWorkloadDTO>> unhealthyByNs = new TreeMap<>();
        // 仅将 Deployment 和 StatefulSet 纳入工作负载异常列表，DaemonSet 仍计入资源数量。
        collectUnhealthy(depByNs, KIND_DEPLOYMENT, unhealthyByNs);
        collectUnhealthy(stsByNs, KIND_STATEFULSET, unhealthyByNs);

        Map<String, NamespaceSnapshotDTO> out = new TreeMap<>();
        for (String ns : unionKeys(podsByNs, depByNs, stsByNs, dsByNs, svcByNs, quotaByNs, pvcByNs)) {
            NamespaceSnapshotDTO s = new NamespaceSnapshotDTO();
            // 同一空间的资源数量、容器申请量和配额都从本批分组计算。
            s.setStat(rowOf(ns, podsByNs, depByNs, stsByNs, dsByNs, svcByNs, quotaByNs, pvcByNs));
            // 异常名单：排序 + 每 ns 封顶；但计数与 reason 分组必须取**全量**（在封顶之前算）
            List<AbnormalPodDTO> abnormal = abnormalOf(podsByNs.get(ns), nowEpochSecond);
            // 展示名单按严重度和重启次数排序后截断，下面的总数和原因分组仍取完整列表。
            s.setAbnormalPods(sortAndCap(abnormal));
            s.setAbnormalPodCount(abnormal.size());
            s.setAbnormalPodReasonCounts(reasonCounts(abnormal));
            List<UnhealthyWorkloadDTO> unhealthy = unhealthyByNs.getOrDefault(ns, List.of());
            s.setUnhealthyWorkloads(sortAndCapWorkloads(unhealthy));
            s.setUnhealthyWorkloadCount(unhealthy.size());
            s.setSampledAt(nowEpochSecond * 1000L);
            out.put(ns, s);
        }
        return out;
    }

    /** 单个 ns 的 per-ns 行：把原先散在 {@code aggregate} 里的 {@link NsAcc} 累加逻辑收进「一个 ns 的全部输入」这一个函数。 */
    private static NamespaceStatDTO rowOf(String ns,
                                          Map<String, List<Pod>> podsByNs,
                                          Map<String, List<Deployment>> depByNs,
                                          Map<String, List<StatefulSet>> stsByNs,
                                          Map<String, List<DaemonSet>> dsByNs,
                                          Map<String, List<Service>> svcByNs,
                                          Map<String, List<ResourceQuota>> quotaByNs,
                                          Map<String, List<PersistentVolumeClaim>> pvcByNs) {
        NsAcc acc = new NsAcc();
        List<Pod> pods = orEmpty(podsByNs.get(ns));
        acc.podCount = pods.size();
        for (Pod pod : pods) {
            // 资源用量累计普通容器声明的请求和上限，不从运行阶段推算实际消耗。
            addPodResources(acc, pod);
            // 状态计数使用与异常列表相同的原因判定，容器异常可覆盖 Pod 的阶段。
            countPhase(acc, pod);
        }
        acc.deployCount = orEmpty(depByNs.get(ns)).size();
        acc.stsCount = orEmpty(stsByNs.get(ns)).size();
        acc.dsCount = orEmpty(dsByNs.get(ns)).size();
        acc.svcCount = orEmpty(svcByNs.get(ns)).size();
        acc.pvcCount = orEmpty(pvcByNs.get(ns)).size();
        for (ResourceQuota rq : orEmpty(quotaByNs.get(ns))) {
            applyQuota(acc, rq);
        }
        return acc.toDTO(ns);
    }

    /** 出现过的全部 ns（各族键的并集），按升序 —— 保证「只有 DaemonSet / 只有 quota 的 ns」也出一行。 */
    @SafeVarargs
    private static List<String> unionKeys(Map<String, ?>... maps) {
        TreeSet<String> keys = new TreeSet<>();
        for (Map<String, ?> m : maps) {
            keys.addAll(m.keySet());
        }
        return new ArrayList<>(keys);
    }

    /** 一批 workload 的 per-ns 分桶里归出不健康项，落到 unhealthyByNs（顺带判定的口径见 {@link #unhealthyOf}）。 */
    private static <T extends HasMetadata> void collectUnhealthy(Map<String, List<T>> byNs, String kind,
                                                                 Map<String, List<UnhealthyWorkloadDTO>> out) {
        byNs.forEach((ns, items) -> {
            for (T item : items) {
                UnhealthyWorkloadDTO bad = unhealthyOf(item, kind);
                if (bad != null) {
                    out.computeIfAbsent(ns, k -> new ArrayList<>()).add(bad);
                }
            }
        });
    }

    // ==================== workloads ====================

    /**
     * 不健康工作负载投影（口径 §3：{@code status.readyReplicas < spec.replicas}）；健康返回 null。
     * <p>两个缺省值的取法：{@code spec.replicas} 省略即 <b>1</b>（K8s 默认值），{@code readyReplicas} 缺席按
     * <b>0</b> 计 —— 于是「刚创建还没起来」会正确地进清单，而 {@code replicas: 0}（有意缩容到零）不会。
     * <p>只处理 Deployment / StatefulSet：DaemonSet 没有 replicas 语义（它的期望数是节点数）。
     */
    static UnhealthyWorkloadDTO unhealthyOf(HasMetadata item, String kind) {
        int replicas;
        Integer ready;
        if (item instanceof Deployment d) {
            replicas = d.getSpec() != null ? replicasOrOne(d.getSpec().getReplicas()) : 1;
            ready = d.getStatus() != null ? d.getStatus().getReadyReplicas() : null;
        } else if (item instanceof StatefulSet s) {
            replicas = s.getSpec() != null ? replicasOrOne(s.getSpec().getReplicas()) : 1;
            ready = s.getStatus() != null ? s.getStatus().getReadyReplicas() : null;
        } else {
            return null;
        }
        int readyReplicas = ready == null ? 0 : Math.max(ready, 0);
        if (readyReplicas >= replicas) {
            return null;
        }
        UnhealthyWorkloadDTO dto = new UnhealthyWorkloadDTO();
        dto.setNamespace(namespaceOf(item));
        dto.setName(item.getMetadata() != null ? item.getMetadata().getName() : null);
        dto.setKind(kind);
        dto.setReadyReplicas(readyReplicas);
        dto.setReplicas(replicas);
        return dto;
    }

    /** {@code spec.replicas} 省略即 1；负值不合法，按 0 计以免凭空造出「副本不足」。 */
    private static int replicasOrOne(Integer replicas) {
        return replicas == null ? 1 : Math.max(replicas, 0);
    }

    /** 缺得最多的排前面 → ns/name 定序（结果稳定，单测可断言顺序）。 */
    private static List<UnhealthyWorkloadDTO> sortAndCapWorkloads(List<UnhealthyWorkloadDTO> list) {
        return list.stream()
                .sorted(Comparator.comparingInt((UnhealthyWorkloadDTO w) -> w.getReplicas() - w.getReadyReplicas()).reversed()
                        .thenComparing(UnhealthyWorkloadDTO::getNamespace, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(UnhealthyWorkloadDTO::getName, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(UNHEALTHY_WORKLOAD_CAP)
                .toList();
    }

    // ==================== pods ====================

    /** 按优先级最高的原因统计 Pod。仅有 Pending 原因时计入等待，Running 和 Succeeded 要求无异常。 */
    private static void countPhase(NsAcc acc, Pod pod) {
        String reason = abnormalReason(pod);
        String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
        if ("Pending".equals(reason)) {
            acc.podPending++;
        } else if (reason == null && "Running".equals(phase)) {
            acc.podRunning++;
        } else if (reason == null && "Succeeded".equals(phase)) {
            acc.podSucceeded++;
        }
    }

    /** 累加一个 pod 的 requests/limits（只算 {@code spec.containers}，口径同节点页）。 */
    private static void addPodResources(NsAcc acc, Pod pod) {
        if (pod.getSpec() == null || pod.getSpec().getContainers() == null) {
            return;
        }
        for (Container c : pod.getSpec().getContainers()) {
            ResourceRequirements res = c.getResources();
            if (res == null) {
                continue;
            }
            acc.cpuRequest = add(acc.cpuRequest, base(res.getRequests(), "cpu"));
            acc.memRequest = add(acc.memRequest, base(res.getRequests(), "memory"));
            acc.cpuLimit = add(acc.cpuLimit, base(res.getLimits(), "cpu"));
            acc.memLimit = add(acc.memLimit, base(res.getLimits(), "memory"));
        }
    }

    /** 异常 Pod 投影；健康返回 null。 */
    static AbnormalPodDTO abnormalOf(Pod pod, long nowEpochSecond) {
        String reason = abnormalReason(pod);
        if (reason == null) {
            return null;
        }
        AbnormalPodDTO dto = new AbnormalPodDTO();
        dto.setNamespace(namespaceOf(pod));
        dto.setName(pod.getMetadata() != null ? pod.getMetadata().getName() : null);
        dto.setPhase(pod.getStatus() != null ? pod.getStatus().getPhase() : null);
        dto.setReason(reason);
        dto.setRestarts(restartsOf(pod));
        dto.setNode(pod.getSpec() != null ? pod.getSpec().getNodeName() : null);
        dto.setAgeSeconds(ageSecondsOf(pod, nowEpochSecond));
        return dto;
    }

    /**
     * 一批 pod 的异常投影（逐 pod 复用 {@link #abnormalOf(Pod, long)}，丢弃健康项）；<b>不封顶</b> ——
     * 调用方据此同时得到「全量计数 / reason 分组」与「排序封顶后的名单」。
     */
    private static List<AbnormalPodDTO> abnormalOf(List<Pod> pods, long nowEpochSecond) {
        List<AbnormalPodDTO> out = new ArrayList<>();
        for (Pod pod : orEmpty(pods)) {
            AbnormalPodDTO ab = abnormalOf(pod, nowEpochSecond);
            if (ab != null) {
                out.add(ab);
            }
        }
        return out;
    }

    /**
     * 异常判定的唯一出处（口径见类注释）。返回归组用的 reason（最严重那个），健康返回 null。
     * <p>init 容器用同一判据：卡在 {@code Init:CrashLoopBackOff} 的 Pod 其 phase 也是 Pending，
     * 不查 init 就只能笼统归到「Pending」—— 而那正是最该被一眼看见的一种。
     */
    static String abnormalReason(Pod pod) {
        PodStatus st = pod.getStatus();
        if (st == null) {
            return null;
        }
        String best = null;
        String phase = st.getPhase();
        if ("Pending".equals(phase) || "Failed".equals(phase) || "Unknown".equals(phase)) {
            best = phase;
        }
        // 将普通容器中最严重的异常与 Pod 阶段比较，保留严重度更高的原因。
        best = worse(best, worstContainerReason(st.getContainerStatuses()));
        // 初始化容器参与同一次比较，避免把具体的启动错误仅归为 Pending。
        return worse(best, worstContainerReason(st.getInitContainerStatuses()));
    }

    /** 一组容器状态里最严重的异常 reason；都没有返回 null。 */
    private static String worstContainerReason(List<ContainerStatus> statuses) {
        String best = null;
        for (ContainerStatus cs : orEmpty(statuses)) {
            String r = containerReason(cs);
            if (r != null && severity(r) > severity(best)) {
                best = r;
            }
        }
        return best;
    }

    /** 单容器：waiting 的拉镜像/崩溃重启、terminated 的 OOM/Error；其余（Running/Completed）返回 null。 */
    private static String containerReason(ContainerStatus cs) {
        if (cs == null || cs.getState() == null) {
            return null;
        }
        ContainerStateWaiting waiting = cs.getState().getWaiting();
        if (waiting != null) {
            String r = waiting.getReason();
            if ("CrashLoopBackOff".equals(r) || "ImagePullBackOff".equals(r) || "ErrImagePull".equals(r)) {
                return r;
            }
        }
        ContainerStateTerminated terminated = cs.getState().getTerminated();
        if (terminated != null) {
            String r = terminated.getReason();
            // "Completed"（正常退出）不在此列 —— 那是 Job/CronJob 的成功态
            if ("OOMKilled".equals(r) || "Error".equals(r)) {
                return r;
            }
        }
        return null;
    }

    /** 取更严重的那个（null 视为最轻）。 */
    private static String worse(String a, String b) {
        if (b == null) {
            return a;
        }
        return severity(b) > severity(a) ? b : a;
    }

    /** 严重度：既用于「一个 pod 命中多个异常时取哪个」，也用于明细清单排序。 */
    private static int severity(String reason) {
        return switch (reason == null ? "" : reason) {
            case "CrashLoopBackOff" -> 100;
            case "OOMKilled" -> 90;
            case "ImagePullBackOff" -> 80;
            case "ErrImagePull" -> 70;
            case "Error" -> 60;
            case "Failed" -> 50;
            case "Unknown" -> 40;
            case "Pending" -> 30;
            default -> 0;
        };
    }

    /** 严重度降序 → 重启次数降序 → ns/name 升序（结果稳定，单测可断言顺序）。 */
    private static List<AbnormalPodDTO> sortAndCap(List<AbnormalPodDTO> abnormal) {
        return abnormal.stream()
                .sorted(Comparator.comparingInt((AbnormalPodDTO p) -> severity(p.getReason())).reversed()
                        .thenComparing(Comparator.comparingInt(AbnormalPodDTO::getRestarts).reversed())
                        .thenComparing(AbnormalPodDTO::getNamespace, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(AbnormalPodDTO::getName, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(ABNORMAL_POD_CAP)
                .toList();
    }

    /**
     * 异常 Pod 按 reason 分组计数（<b>全量</b>，在封顶之前算）。
     * <p>顺序：严重度降序 → 计数降序（结果稳定，首屏 chip 的顺序不随 pod 名单抖动）。
     */
    private static Map<String, Integer> reasonCounts(List<AbnormalPodDTO> abnormal) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (AbnormalPodDTO p : abnormal) {
            counts.merge(p.getReason() == null ? "Unknown" : p.getReason(), 1, Integer::sum);
        }
        return orderReasonCounts(counts);
    }

    /**
     * 各切片的 reason 分组求和（全量计数之和）—— 全局的计数由此合并，顺序同样走
     * {@link #orderReasonCounts}，故全局 chip 顺序与单 ns 一致。
     */
    private static Map<String, Integer> mergeReasonCounts(Collection<NamespaceSnapshotDTO> snapshots) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (NamespaceSnapshotDTO s : snapshots) {
            if (s.getAbnormalPodReasonCounts() != null) {
                s.getAbnormalPodReasonCounts().forEach((reason, n) -> counts.merge(reason, n, Integer::sum));
            }
        }
        return orderReasonCounts(counts);
    }

    /** reason 计数的稳定顺序：严重度降序 → 计数降序（单份统计与切片求和共用这一处排序）。 */
    private static Map<String, Integer> orderReasonCounts(Map<String, Integer> counts) {
        Map<String, Integer> out = new LinkedHashMap<>();
        counts.entrySet().stream()
                .sorted(Comparator.comparingInt((Map.Entry<String, Integer> e) -> severity(e.getKey())).reversed()
                        .thenComparing(Map.Entry::getValue, Comparator.<Integer>reverseOrder()))
                .forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }

    /** Σ 全部容器（含 init）重启次数。 */
    private static int restartsOf(Pod pod) {
        PodStatus st = pod.getStatus();
        if (st == null) {
            return 0;
        }
        int n = 0;
        for (ContainerStatus cs : orEmpty(st.getContainerStatuses())) {
            n += cs.getRestartCount() == null ? 0 : cs.getRestartCount();
        }
        for (ContainerStatus cs : orEmpty(st.getInitContainerStatuses())) {
            n += cs.getRestartCount() == null ? 0 : cs.getRestartCount();
        }
        return n;
    }

    /** creationTimestamp（RFC3339）→ 至今秒数；解析失败返回 null（不猜）。 */
    private static Long ageSecondsOf(Pod pod, long nowEpochSecond) {
        String ts = pod.getMetadata() != null ? pod.getMetadata().getCreationTimestamp() : null;
        if (ts == null || ts.isBlank()) {
            return null;
        }
        try {
            return Duration.between(OffsetDateTime.parse(ts).toInstant(), Instant.ofEpochSecond(nowEpochSecond)).getSeconds();
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== nodes ====================

    /**
     * 节点健康投影：Ready + pressure 类型 + kubelet 版本。
     * <p><b>为什么不复用 {@code CoreV1NodeConverter} → NodeDTO</b>：NodeDTO 是节点页的完整契约
     * （角色/污点/容量/地址/多版本…），概览只要 4 个字段；为它引一整个 converter 反而把「概览」
     * 和「节点页」耦上。<b>但判据只有这一处</b>：Ready = {@code conditions[type=Ready].status == "True"}
     * 的读法必须与转换器一致（那边把它映射成 {@code NodeDTO.status}），改口径时两处一起看。
     */
    static NodeHealthDTO healthOf(Node node) {
        NodeHealthDTO dto = new NodeHealthDTO();
        dto.setName(node.getMetadata() != null ? node.getMetadata().getName() : null);
        List<String> pressures = new ArrayList<>();
        boolean ready = false;
        if (node.getStatus() != null) {
            for (NodeCondition c : orEmpty(node.getStatus().getConditions())) {
                if (READY.equals(c.getType())) {
                    ready = "True".equals(c.getStatus());
                } else if (PRESSURE_TYPES.contains(c.getType()) && "True".equals(c.getStatus())) {
                    pressures.add(c.getType());
                }
            }
            if (node.getStatus().getNodeInfo() != null) {
                dto.setVersion(node.getStatus().getNodeInfo().getKubeletVersion());
            }
        }
        dto.setReady(ready);
        dto.setPressures(pressures);
        return dto;
    }

    private static BigDecimal allocatableOf(Node node, String key) {
        if (node.getStatus() == null || node.getStatus().getAllocatable() == null) {
            return null;
        }
        return QuantityUtil.toBase(node.getStatus().getAllocatable().get(key));
    }

    // ==================== storage ====================

    private static BigDecimal capacityOf(PersistentVolume pv) {
        if (pv.getSpec() == null || pv.getSpec().getCapacity() == null) {
            return null;
        }
        return QuantityUtil.toBase(pv.getSpec().getCapacity().get("storage"));
    }

    private static String phaseOf(PersistentVolume pv) {
        return pv.getStatus() != null ? pv.getStatus().getPhase() : null;
    }

    private static String phaseOf(PersistentVolumeClaim pvc) {
        return pvc.getStatus() != null ? pvc.getStatus().getPhase() : null;
    }

    // ==================== quota ====================

    /**
     * 配额落到 per-ns 行。<b>hard 取 spec、used 取 status</b> —— 与 {@code CoreV1ResourceQuotaConverter}
     * （命名空间页 / 配额编辑器）同一口径：spec 是期望值且创建即写入，status 只有控制器算得出；
     * 两边取同一份数据，概览表的配额列才不会和命名空间页对不上。
     */
    private static void applyQuota(NsAcc acc, ResourceQuota rq) {
        Map<String, Quantity> hard = rq.getSpec() == null ? null : rq.getSpec().getHard();
        Map<String, Quantity> used = rq.getStatus() == null ? null : rq.getStatus().getUsed();
        // 同一空间存在多条配额时逐项累加，所有配额均未声明的项保持为空。
        acc.quotaPodsHard = merge(acc.quotaPodsHard, base(hard, "pods"));
        acc.quotaPodsUsed = merge(acc.quotaPodsUsed, base(used, "pods"));
        acc.quotaPvcHard = merge(acc.quotaPvcHard, base(hard, "persistentvolumeclaims"));
        acc.quotaPvcUsed = merge(acc.quotaPvcUsed, base(used, "persistentvolumeclaims"));
        // CPU 和内存的请求配额取自 spec，已用量单独读取控制器上报的 status。
        acc.quotaCpuHard = merge(acc.quotaCpuHard, rq.getSpec() == null ? null : base(rq.getSpec().getHard(), QUOTA_CPU));
        acc.quotaMemHard = merge(acc.quotaMemHard, rq.getSpec() == null ? null : base(rq.getSpec().getHard(), QUOTA_MEMORY));
        ResourceQuotaStatus st = rq.getStatus();
        acc.quotaCpuUsed = merge(acc.quotaCpuUsed, st == null ? null : base(st.getUsed(), QUOTA_CPU));
        acc.quotaMemUsed = merge(acc.quotaMemUsed, st == null ? null : base(st.getUsed(), QUOTA_MEMORY));
        // limits 与 requests 分列统计，避免把资源上限计入请求配额。
        acc.quotaLimitCpuHard = merge(acc.quotaLimitCpuHard, rq.getSpec() == null ? null : base(rq.getSpec().getHard(), QUOTA_LIMIT_CPU));
        acc.quotaLimitMemHard = merge(acc.quotaLimitMemHard, rq.getSpec() == null ? null : base(rq.getSpec().getHard(), QUOTA_LIMIT_MEMORY));
        acc.quotaLimitCpuUsed = merge(acc.quotaLimitCpuUsed, st == null ? null : base(st.getUsed(), QUOTA_LIMIT_CPU));
        acc.quotaLimitMemUsed = merge(acc.quotaLimitMemUsed, st == null ? null : base(st.getUsed(), QUOTA_LIMIT_MEMORY));
    }

    /**
     * 配额用的合并：两边都缺席 → <b>null</b>（保持「没有配额」而不是 0）。
     * 若这里退化成 {@link #add}，「只限 pod 数、没限 CPU」的 quota 会把 CPU 列显示成 0 ——
     * 读起来是「CPU 配额为 0（全被禁）」，与事实相反。故与累加语义分开。
     */
    private static BigDecimal merge(BigDecimal a, BigDecimal b) {
        if (b == null) {
            return a;
        }
        return a == null ? b : a.add(b);
    }

    // ==================== 通用小工具 ====================

    /** 按 metadata.namespace 分桶（无 namespace 的条目忽略）；TreeMap = 按 ns 升序。 */
    private static <T extends HasMetadata> Map<String, List<T>> groupByNamespace(List<T> items) {
        Map<String, List<T>> out = new TreeMap<>();
        for (T item : orEmpty(items)) {
            String ns = namespaceOf(item);
            if (ns != null) {
                out.computeIfAbsent(ns, k -> new ArrayList<>()).add(item);
            }
        }
        return out;
    }

    private static String namespaceOf(HasMetadata item) {
        if (item == null || item.getMetadata() == null) {
            return null;
        }
        String ns = item.getMetadata().getNamespace();
        return ns == null || ns.isBlank() ? null : ns;
    }

    private static BigDecimal base(Map<String, Quantity> quantities, String key) {
        return quantities == null ? null : QuantityUtil.toBase(quantities.get(key));
    }

    /** null-safe 相加（null 当 0；两侧都 null 时返回 0 而不是 null —— 合计值不存在「未知」语义）。 */
    private static BigDecimal add(BigDecimal a, BigDecimal b) {
        if (a == null) {
            a = BigDecimal.ZERO;
        }
        return b == null ? a : a.add(b);
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    /** 总量行 = 各 per-ns 行之和 + 集群级的 PV 计数/命名空间数。 */
    private static ClusterTotalDTO totalOf(Collection<NamespaceStatDTO> rows, StorageStatDTO storage) {
        ClusterTotalDTO t = new ClusterTotalDTO();
        t.setCpuRequest(BigDecimal.ZERO);
        t.setMemRequest(BigDecimal.ZERO);
        t.setCpuLimit(BigDecimal.ZERO);
        t.setMemLimit(BigDecimal.ZERO);
        for (NamespaceStatDTO r : rows) {
            t.setCpuRequest(add(t.getCpuRequest(), r.getCpuRequest()));
            t.setMemRequest(add(t.getMemRequest(), r.getMemRequest()));
            t.setCpuLimit(add(t.getCpuLimit(), r.getCpuLimit()));
            t.setMemLimit(add(t.getMemLimit(), r.getMemLimit()));
            t.setPodCount(t.getPodCount() + r.getPodCount());
            t.setPodRunning(t.getPodRunning() + r.getPodRunning());
            t.setPodPending(t.getPodPending() + r.getPodPending());
            t.setPodSucceeded(t.getPodSucceeded() + r.getPodSucceeded());
            t.setDeploymentCount(t.getDeploymentCount() + r.getDeployCount());
            t.setStatefulsetCount(t.getStatefulsetCount() + r.getStsCount());
            t.setDaemonsetCount(t.getDaemonsetCount() + r.getDsCount());
            t.setServiceCount(t.getServiceCount() + r.getSvcCount());
            t.setPvcCount(t.getPvcCount() + r.getPvcCount());
        }
        t.setNamespaceCount(rows.size());
        t.setPvCount(storage.getPvCount());
        return t;
    }

    /** 可变累加器（逐对象归并的阶段用；最后一次性转成 DTO）。 */
    private static final class NsAcc {
        private int podCount;
        private int podRunning;
        private int podPending;
        private int podSucceeded;
        private int deployCount;
        private int stsCount;
        private int dsCount;
        private int svcCount;
        private int pvcCount;
        private BigDecimal cpuRequest;
        private BigDecimal memRequest;
        private BigDecimal cpuLimit;
        private BigDecimal memLimit;
        private BigDecimal quotaPodsHard;
        private BigDecimal quotaPodsUsed;
        private BigDecimal quotaPvcHard;
        private BigDecimal quotaPvcUsed;
        private BigDecimal quotaCpuHard;
        private BigDecimal quotaMemHard;
        private BigDecimal quotaCpuUsed;
        private BigDecimal quotaMemUsed;
        private BigDecimal quotaLimitCpuHard;
        private BigDecimal quotaLimitMemHard;
        private BigDecimal quotaLimitCpuUsed;
        private BigDecimal quotaLimitMemUsed;

        private NamespaceStatDTO toDTO(String namespace) {
            NamespaceStatDTO d = new NamespaceStatDTO();
            d.setNamespace(namespace);
            d.setPodCount(podCount);
            d.setPodRunning(podRunning);
            d.setPodPending(podPending);
            d.setPodSucceeded(podSucceeded);
            d.setDeployCount(deployCount);
            d.setStsCount(stsCount);
            d.setDsCount(dsCount);
            d.setSvcCount(svcCount);
            d.setPvcCount(pvcCount);
            d.setCpuRequest(cpuRequest);
            d.setMemRequest(memRequest);
            d.setCpuLimit(cpuLimit);
            d.setMemLimit(memLimit);
            d.setQuotaPodsHard(quotaPodsHard);
            d.setQuotaPodsUsed(quotaPodsUsed);
            d.setQuotaPvcHard(quotaPvcHard);
            d.setQuotaPvcUsed(quotaPvcUsed);
            d.setQuotaCpuHard(quotaCpuHard);
            d.setQuotaMemHard(quotaMemHard);
            d.setQuotaCpuUsed(quotaCpuUsed);
            d.setQuotaMemUsed(quotaMemUsed);
            d.setQuotaLimitCpuHard(quotaLimitCpuHard);
            d.setQuotaLimitMemHard(quotaLimitMemHard);
            d.setQuotaLimitCpuUsed(quotaLimitCpuUsed);
            d.setQuotaLimitMemUsed(quotaLimitMemUsed);
            return d;
        }
    }
}

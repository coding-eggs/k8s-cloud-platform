package com.coding.platformapi.metrics;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.DeploymentDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.dto.ReplicaSetDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.metrics.dto.ClusterMetricsRequest;
import com.coding.platformapi.metrics.dto.MetricPoint;
import com.coding.platformapi.metrics.dto.MetricSeries;
import com.coding.platformapi.metrics.dto.MetricSeriesResponse;
import com.coding.platformapi.metrics.dto.MiddlewareMetricsResponse;
import com.coding.platformapi.metrics.dto.MeshTopologyRequest;
import com.coding.platformapi.metrics.dto.MeshTopologyResponse;
import com.coding.platformapi.metrics.dto.NodeCurrentMetric;
import com.coding.platformapi.metrics.dto.NodeMetricsRequest;
import com.coding.platformapi.metrics.dto.NamespaceMetricsRequest;
import com.coding.platformapi.metrics.dto.WorkloadMetricsRequest;
import com.coding.platformapi.metrics.labels.DeviceLabels;
import com.coding.platformapi.metrics.labels.MeshEdgeLabels;
import com.coding.platformapi.metrics.labels.MeshErrorLabels;
import com.coding.platformapi.metrics.labels.MeshLatencyLabels;
import com.coding.platformapi.metrics.labels.MetricLabels;
import com.coding.platformapi.metrics.labels.DestinationWorkloadLabels;
import com.coding.platformapi.metrics.labels.NamespaceLabels;
import com.coding.platformapi.metrics.labels.WaypointPodLabels;
import com.coding.platformapi.metrics.model.PromResult;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 指标业务层：每个方法对应一个接口，**各自拼自己的 sql**（占位符数量/顺序由该条查询自定）、
 * 各自调 {@code client.queryRange}、各自组响应。不抽统一的"拼 SQL + 填参"层——不同查询占位符不同，统一抽象反而写不动。
 * <p>仅保留纯机械转换：{@link #clusterName}（clusterId→名）、{@link #toSeries}（Thanos 行→点序列）。
 */
@Slf4j
@Service
public class MetricsService implements AutoCloseable {

    /** step（秒）：当前默认 30s；要更大时间宽度时调这里 + 前端预设即可，接口不改。 */
    private static final int STEP = 15;

    private final K8sClusterMapper clusterMapper;
    private final ThanosQueryClient client;
    /** 通用 k8s-server 资源 client：Deployment 指标需先列出其名下 ReplicaSet（见 {@link #resolveOwner}）。 */
    private final K8sClient resourceClient;
    private final ThreadPoolExecutor topologyPool;
    private final Duration topologyTimeout;

    @Autowired
    public MetricsService(K8sClusterMapper clusterMapper, ThanosQueryClient client, K8sClient resourceClient) {
        // 每次六路并发，最多同时执行四组，另容纳四组排队。队列等待计入请求时限。
        this(clusterMapper, client, resourceClient, 24, Duration.ofSeconds(8));
    }

    MetricsService(K8sClusterMapper clusterMapper, ThanosQueryClient client, K8sClient resourceClient,
                   int workers, Duration timeout) {
        this.clusterMapper = clusterMapper;
        this.client = client;
        this.resourceClient = resourceClient;
        this.topologyTimeout = timeout;
        this.topologyPool = new ThreadPoolExecutor(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(workers), Thread.ofPlatform().name("mesh-topology-", 1).daemon().factory(),
                new ThreadPoolExecutor.AbortPolicy());
        topologyPool.allowCoreThreadTimeOut(true);
    }

    @Override
    @PreDestroy
    public void close() {
        topologyPool.shutdownNow();
    }

    // ===== Pod 维度（占位符：cluster, ns, pod[, 方向]）=====

    /** 查询 Pod 的 CPU 指标。 */
    public MetricSeriesResponse podCpu(WorkloadMetricsRequest req) {
        String sql = String.format(MetricQuery.POD_CPU_USED.sql(), clusterName(req.getClusterId()), AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName()));
        return new MetricSeriesResponse("核", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询 Pod 内存指标序列。 */
    public MetricSeriesResponse podMemory(WorkloadMetricsRequest req) {
        String sql = String.format(MetricQuery.POD_MEMORY_USED.sql(),
                clusterName(req.getClusterId()), AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName()));
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询 Pod 网络指标序列。 */
    public MetricSeriesResponse podNetwork(WorkloadMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 本条占位符顺序：direction, cluster, ns, pod；方向 %s = receive|transmit → RX / TX（netns 在 pod 级，container="POD"）
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", query(String.format(MetricQuery.POD_NETWORK_RECEIVE.sql(), c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req)),
                toSeries("TX", query(String.format(MetricQuery.POD_NETWORK_TRANSMIT.sql(), c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req))));
    }

    /** 查询 Pod 磁盘指标序列。 */
    public MetricSeriesResponse podDisk(WorkloadMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 本条占位符顺序：direction, cluster, ns, pod；方向 %s = reads|writes → 读 / 写
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("读", query(String.format(MetricQuery.POD_DISK_READ.sql(),  c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req)),
                toSeries("写", query(String.format(MetricQuery.POD_DISK_WRITE.sql(),  c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req))));
    }

    // ===== 工作负载维度（占位符 = owner_kind, owner_name[正则]；网络/磁盘再前置一个方向）=====
    // pod 归并到工作负载靠 kube_pod_owner。Deployment 的 pod 实际归 ReplicaSet 管，不能直接按
    // owner_kind=Deployment 查——resolveOwner 先列出其名下 RS，把 RS 名拼成 owner_name 正则。

    public MetricSeriesResponse workloadCpu(WorkloadMetricsRequest req) {
        Owner o = resolveOwner(req);
        String sql = workloadSql(MetricQuery.WORKLOAD_CPU_USED, req, o);
        return new MetricSeriesResponse("核", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询工作负载内存指标序列。 */
    public MetricSeriesResponse workloadMemory(WorkloadMetricsRequest req) {
        Owner o = resolveOwner(req);
        String sql = workloadSql(MetricQuery.WORKLOAD_MEMORY_USED, req, o);
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询工作负载网络指标序列。 */
    public MetricSeriesResponse workloadNetwork(WorkloadMetricsRequest req) {
        Owner o = resolveOwner(req);
        // 方向 %s = receive|transmit（netns 在 pod 级，container="POD"），后两位 owner_kind/owner_name
        String rx = workloadSql(MetricQuery.WORKLOAD_NETWORK_RECEIVE, req, o);
        String tx = workloadSql(MetricQuery.WORKLOAD_NETWORK_TRANSMIT, req, o);
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", query(rx, req)),
                toSeries("TX", query(tx, req))));
    }

    /** 查询工作负载磁盘指标序列。 */
    public MetricSeriesResponse workloadDisk(WorkloadMetricsRequest req) {
        Owner o = resolveOwner(req);
        String read = workloadSql(MetricQuery.WORKLOAD_DISK_READ, req, o);
        String write = workloadSql(MetricQuery.WORKLOAD_DISK_WRITE, req, o);
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("读", query(read, req)),
                toSeries("写", query(write, req))));
    }

    // ===== 中间件实例维度（%s = clusterName, namespace, pod 名正则）=====
    // 一个实例可能由多个工作负载组成（ES+Kibana、Redis 哨兵两个 CR、Kafka 的 StrimziPodSet），
    // 按 owner 归并覆盖不全，改由调用方给「该实例全部 Pod 名」拼成的正则。
    public MiddlewareMetricsResponse middlewareInstance(
            String clusterId, String namespace, String podRegex, long start, long end) {
        String c = clusterName(clusterId);
        return new MiddlewareMetricsResponse(
                new MetricSeriesResponse("核", List.of(toSeries("用量", queryAt(
                        String.format(MetricQuery.INSTANCE_CPU_USED.sql(), c, namespace, podRegex), start, end)))),
                new MetricSeriesResponse("字节", List.of(toSeries("用量", queryAt(
                        String.format(MetricQuery.INSTANCE_MEMORY_USED.sql(), c, namespace, podRegex), start, end)))),
                new MetricSeriesResponse("字节/秒", List.of(
                        toSeries("RX", queryAt(String.format(MetricQuery.INSTANCE_NETWORK_RECEIVE.sql(), c, namespace, podRegex), start, end)),
                        toSeries("TX", queryAt(String.format(MetricQuery.INSTANCE_NETWORK_TRANSMIT.sql(), c, namespace, podRegex), start, end)))),
                new MetricSeriesResponse("字节/秒", List.of(
                        toSeries("读", queryAt(String.format(MetricQuery.INSTANCE_DISK_READ.sql(), c, namespace, podRegex), start, end)),
                        toSeries("写", queryAt(String.format(MetricQuery.INSTANCE_DISK_WRITE.sql(), c, namespace, podRegex), start, end)))),
                List.of());
    }

    /**
     * 一条业务指标：PromQL 由 {@code MiddlewareCatalog} 声明（三个 {@code %s} = cluster / namespace / pod 正则），
     * 这里只负责把实例维度套进去。
     */
    public MetricSeriesResponse businessMetric(String clusterId, String namespace, String podRegex,
                                               String query, String unit, long start, long end) {
        String c = clusterName(clusterId);
        return new MetricSeriesResponse(unit, List.of(toSeries("用量",
                queryAt(String.format(query, c, namespace, podRegex), start, end))));
    }

    // ===== 节点维度（%s = instance，形如 "<internalIp>:9100"）=====

    /** 查询节点的 CPU 指标。 */
    public MetricSeriesResponse nodeCpu(NodeMetricsRequest req) {
        String sql = String.format(MetricQuery.NODE_CPU_USED.sql(), req.getInstance());
        return new MetricSeriesResponse("%", List.of(toSeries("使用率", queryNode(sql, req))));
    }

    /** 查询节点内存指标序列。 */
    public MetricSeriesResponse nodeMemory(NodeMetricsRequest req) {
        String i = req.getInstance();
        return new MetricSeriesResponse("字节", List.of(
                toSeries("Used", queryNode(String.format(MetricQuery.NODE_MEMORY_USED.sql(), i, i), req)),
                toSeries("Cached", queryNode(String.format(MetricQuery.NODE_MEMORY_CACHED.sql(), i), req)),
                toSeries("Buffers", queryNode(String.format(MetricQuery.NODE_MEMORY_BUFFERS.sql(), i), req)),
                toSeries("Free", queryNode(String.format(MetricQuery.NODE_MEMORY_FREE.sql(), i), req))));
    }

    /** 查询节点网络指标序列。 */
    public MetricSeriesResponse nodeNetwork(NodeMetricsRequest req) {
        String i = req.getInstance();
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", queryNode(String.format(MetricQuery.NODE_NETWORK_RECEIVE.sql(), i), req)),
                toSeries("TX", queryNode(String.format(MetricQuery.NODE_NETWORK_TRANSMIT.sql(), i), req))));
    }

    /** 磁盘按设备拆线：读/写各一条，图例 = "<device> 读" / "<device> 写"。 */
    public MetricSeriesResponse nodeDisk(NodeMetricsRequest req) {
        String i = req.getInstance();
        List<PromResult<DeviceLabels>> read = client.queryRange(
                String.format(MetricQuery.NODE_DISK_READ.sql(), i), req.getStart(), req.getEnd(), STEP, DeviceLabels.class);
        List<PromResult<DeviceLabels>> write = client.queryRange(
                String.format(MetricQuery.NODE_DISK_WRITE.sql(), i), req.getStart(), req.getEnd(), STEP, DeviceLabels.class);
        Map<String, List<MetricPoint>> readByDev = groupByDevice(read);
        Map<String, List<MetricPoint>> writeByDev = groupByDevice(write);
        Set<String> devices = new LinkedHashSet<>();
        devices.addAll(readByDev.keySet());
        devices.addAll(writeByDev.keySet());
        List<MetricSeries> series = new ArrayList<>();
        for (String dev : devices) {
            MetricSeries r = new MetricSeries();
            r.setLegend(dev + " 读");
            r.setPoints(readByDev.getOrDefault(dev, List.of()));
            series.add(r);
            MetricSeries w = new MetricSeries();
            w.setLegend(dev + " 写");
            w.setPoints(writeByDev.getOrDefault(dev, List.of()));
            series.add(w);
        }
        return new MetricSeriesResponse("字节/秒", series);
    }

    /** 只取最近两分钟、能关联物理设备 UUID 的原始样本，保留实际采样时间。 */
    public void readGpuMemory(String clusterId, String node, NodeGpuDTO gpu) {
        String cluster = clusterName(clusterId);
        try {
            String labels = "__name__=~\"DCGM_FI_DEV_FB_(TOTAL|USED|FREE)\",cluster_name=" + promString(cluster);
            // Use bounded monitor queries for the two exporter label formats.
            // A subquery would replace the original scrape timestamp, so use raw range vectors.
            ArrayList<NodeGpuDTO.DeviceMemory> devices = new ArrayList<NodeGpuDTO.DeviceMemory>();
            long now = Instant.now().getEpochSecond();
            for (String hostLabel : List.of("Hostname", "hostname")) {
                String sql = "{" + labels + "," + hostLabel + "=" + promString(node) + "}[2m]";
                List<PromResult<GpuMemorySamples.Labels>> rows =
                        client.monitor(sql, now - 120, now, 15, true, GpuMemorySamples.Labels.class);
                devices.addAll(GpuMemorySamples.latest(rows, gpu.getBoundContainers()));
                if (!devices.isEmpty()) {
                    break;
                }
            }
            gpu.setDevices(devices);
            gpu.setTelemetry(devices.isEmpty() ? "NO_SAMPLE" : "SAMPLED");
        } catch (CloudPlatformException unavailable) {
            gpu.setTelemetry("UNAVAILABLE");
        }
    }

    private static String promString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    /** 列表页当前用量：逐 instance 即时查 CPU%/内存%（无数据返回 null，前端显示 "-"）。 */
    public Map<String, NodeCurrentMetric> nodeCurrents(String clusterId, List<String> instances) {
        clusterName(clusterId); // 校验集群存在/未删
        Map<String, NodeCurrentMetric> out = new LinkedHashMap<>();
        if (instances == null) {
            return out;
        }
        for (String inst : instances) {
            if (!StringUtils.hasText(inst)) {
                continue;
            }
            NodeCurrentMetric m = new NodeCurrentMetric();
            m.setCpuPercent(firstInstant(String.format(MetricQuery.NODE_CPU_USED.sql(), inst)));
            m.setMemPercent(firstInstant(String.format(MetricQuery.NODE_MEM_PERCENT.sql(), inst, inst, inst)));
            out.put(inst, m);
        }
        return out;
    }

    // ===== 命名空间维度（占位符 = clusterName, namespace；跨该 ns 全部 pod 聚合）=====

    /** 查询命名空间的 CPU 指标。 */
    public MetricSeriesResponse namespaceCpu(NamespaceMetricsRequest req) {
        String sql = String.format(MetricQuery.NAMESPACE_CPU_USED.sql(), clusterName(req.getClusterId()), AppMonitorQueries.literal(req.getNamespace()));
        return new MetricSeriesResponse("核", List.of(toSeries("用量", queryNamespace(sql, req))));
    }

    /** 查询命名空间内存指标序列。 */
    public MetricSeriesResponse namespaceMemory(NamespaceMetricsRequest req) {
        String sql = String.format(MetricQuery.NAMESPACE_MEMORY_USED.sql(), clusterName(req.getClusterId()), AppMonitorQueries.literal(req.getNamespace()));
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", queryNamespace(sql, req))));
    }

    /** 查询命名空间网络指标序列。 */
    public MetricSeriesResponse namespaceNetwork(NamespaceMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", queryNamespace(String.format(MetricQuery.NAMESPACE_NETWORK_RECEIVE.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req)),
                toSeries("TX", queryNamespace(String.format(MetricQuery.NAMESPACE_NETWORK_TRANSMIT.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req))));
    }

    /** 查询命名空间磁盘指标序列。 */
    public MetricSeriesResponse namespaceDisk(NamespaceMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("读", queryNamespace(String.format(MetricQuery.NAMESPACE_DISK_READ.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req)),
                toSeries("写", queryNamespace(String.format(MetricQuery.NAMESPACE_DISK_WRITE.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req))));
    }

    // ===== 集群维度（占位符 = clusterName；无 ns 过滤 = 全集群聚合）=====
    // 集群概览的「实时 used」口径。used 不碰 K8s 列表 —— 集群概览的 allocatable/allocated 来自
    // k8s-core 聚合快照，used 来自 Thanos，两个平面在展示层拼成三口径（spec §5.4）。

    public MetricSeriesResponse clusterCpu(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_CPU_USED.sql(), clusterName(req.getClusterId()));
        return new MetricSeriesResponse("核", List.of(toSeries("用量", queryCluster(sql, req))));
    }

    /** 查询集群内存指标序列。 */
    public MetricSeriesResponse clusterMemory(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_MEMORY_USED.sql(), clusterName(req.getClusterId()));
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", queryCluster(sql, req))));
    }

    /** 各命名空间的 CPU 用量：一条序列 = 一个命名空间，图例 = 命名空间名（与明细表行对齐）。 */
    public MetricSeriesResponse clusterCpuByNamespace(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_CPU_USED_BY_NS.sql(), clusterName(req.getClusterId()));
        return new MetricSeriesResponse("核", seriesByNamespace(queryClusterByNs(sql, req)));
    }

    /** 各命名空间的内存用量（字节）：同 {@link #clusterCpuByNamespace}。 */
    public MetricSeriesResponse clusterMemoryByNamespace(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_MEMORY_USED_BY_NS.sql(), clusterName(req.getClusterId()));
        return new MetricSeriesResponse("字节", seriesByNamespace(queryClusterByNs(sql, req)));
    }

    // ===== 租户维度（占位符 = clusterName；复用集群的 by(namespace) 语句，用租户的 ns 集合在内存里过滤）=====
    // R10：曲线**不**放 TenantOverviewService —— 它只编排快照/明细；曲线归指标层（同 ClusterController 对集群指标）。
    // R12：作用域是**成对**的 (clusterId → 该集群下本租户的命名空间)，不是两个扁平列表 —— 否则同名 ns 归属别的租户时
    //      会把别人的序列静默并进来。逐集群各查各的、按**该集群自己的 ns 集合**过滤 legend，再把跨集群**同名** ns 的值相加
    //      （同名且都在本租户名下才是对的相加）。有意**不改** clusterCpuByNamespace：那是集群页的 per-ns 多线图。

    /** 租户 CPU 用量曲线（核）：一条「租户合计」；作用域成对给出（clusterId → 该集群下本租户的命名空间）。 */
    public MetricSeriesResponse tenantCpu(String tenantId, Map<String, List<String>> namespacesByCluster, long start, long end) {
        return new MetricSeriesResponse("核",
                List.of(tenantAggregate(tenantId, namespacesByCluster, start, end, MetricQuery.CLUSTER_CPU_USED_BY_NS)));
    }

    /** 租户内存用量曲线（字节）：同 {@link #tenantCpu}。 */
    public MetricSeriesResponse tenantMemory(String tenantId, Map<String, List<String>> namespacesByCluster, long start, long end) {
        return new MetricSeriesResponse("字节",
                List.of(tenantAggregate(tenantId, namespacesByCluster, start, end, MetricQuery.CLUSTER_MEMORY_USED_BY_NS)));
    }

    /**
     * 逐集群取 by(namespace) 序列 → 只留**该集群**下本租户的 ns（过滤 legend）→ 逐时间点求和成一条「租户合计」。
     * <p>按集群各自的 ns 集合过滤（成对作用域）：同名 ns 只有在**各集群都属于本租户**时才会相加，
     * 别的租户在同一集群里占用的同名 ns 不会被并进来。
     */
    private MetricSeries tenantAggregate(String tenantId, Map<String, List<String>> namespacesByCluster,
                                         long start, long end, MetricQuery query) {
        // TreeMap：以时间戳升序收敛（同一 ts 跨集群 merge 成一个值）
        Map<Long, Double> sums = new TreeMap<>();
        int clusters = 0;
        if (namespacesByCluster != null) {
            for (Map.Entry<String, List<String>> entry : namespacesByCluster.entrySet()) {
                Set<String> wanted = entry.getValue() == null ? Set.of() : new HashSet<>(entry.getValue());
                String sql = String.format(query.sql(), clusterName(entry.getKey()));
                for (PromResult<NamespaceLabels> r : client.queryRange(sql, start, end, STEP, NamespaceLabels.class)) {
                    String ns = (r.getMetric() != null && StringUtils.hasText(r.getMetric().getNamespace()))
                            ? r.getMetric().getNamespace() : "unknown";
                    if (!wanted.contains(ns)) {
                        continue;   // 不属于本集群下本租户的序列（别的同名 ns 即使同集群返回也滤掉）
                    }
                    for (MetricPoint p : pointsOf(r)) {
                        sums.merge(p.getTs(), p.getValue(), Double::sum);
                    }
                }
                clusters++;
            }
        }
        log.debug("租户 {} 用量曲线：聚合 {} 个集群", tenantId, clusters);

        MetricSeries s = new MetricSeries();
        s.setLegend("租户合计");
        List<MetricPoint> points = new ArrayList<>();
        sums.forEach((ts, v) -> {
            MetricPoint p = new MetricPoint();
            p.setTs(ts);
            p.setValue(v);
            points.add(p);
        });
        s.setPoints(points);
        return s;
    }

    /** 集群网络 IO（字节/秒，RX/TX）。与命名空间级同形，只是去掉了 namespace 过滤（netns 在 pod 级）。 */
    public MetricSeriesResponse clusterNetwork(ClusterMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", queryCluster(String.format(MetricQuery.CLUSTER_NETWORK_RECEIVE.sql(), c), req)),
                toSeries("TX", queryCluster(String.format(MetricQuery.CLUSTER_NETWORK_TRANSMIT.sql(), c), req))));
    }

    /** 集群磁盘 IO（字节/秒，读/写）。与命名空间级同形，设备过滤沿用 `device=~"/dev/dm-.*"`。 */
    public MetricSeriesResponse clusterDisk(ClusterMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("读", queryCluster(String.format(MetricQuery.CLUSTER_DISK_READ.sql(), c), req)),
                toSeries("写", queryCluster(String.format(MetricQuery.CLUSTER_DISK_WRITE.sql(), c), req))));
    }

    // ===== 服务网格拓扑（S2.4）=====
    // 六路指标并发查询，全部返回或按各自规则降级后，在当前线程构建拓扑。

    /** 默认时间窗（秒）：与前端默认的 5m 一致。 */
    private static final int DEFAULT_TOPOLOGY_WINDOW = 300;
    /** 外部网关所在的命名空间 —— 那些节点是"外部入口"，前端画得跟业务节点不一样。 */
    private static final String INGRESS_NAMESPACE = "istio-system";
    /** 边的层级：L7 = 有请求数/响应码/延迟；L4 = 只有连接与字节。 */
    private static final String L7 = "L7";
    private static final String L4 = "L4";
    /** Istio 解析不到工作负载时给的占位值；把它当节点名画出来只会让人困惑。 */
    private static final String UNKNOWN_WORKLOAD = "unknown";

    /**
     * 边两端（都已拼成 `命名空间/工作负载`）。
     *
     * @param source 来源命名空间及工作负载
     * @param target 目标命名空间及工作负载
     */
    private record Pair(String source, String target) { }

    /**
     * 读取网格拓扑，未指定查询时间窗时使用默认值。
     *
     * @param request 集群、可选命名空间和时间窗（秒）
     * @return 网格节点、边及指标可用性
     */
    public MeshTopologyResponse meshTopology(MeshTopologyRequest request) {
        Integer window = request.getWindowSeconds();
        // 缺省时间窗按五分钟查询，非正数由拓扑入口统一处理。
        return meshTopology(request.getClusterId(), request.getNamespace(),
                window == null ? DEFAULT_TOPOLOGY_WINDOW : window);
    }

    /**
     * 六路拓扑查询完成后的原始样本，允许降级的查询失败时对应列表为空。
     *
     * @param edges 按调用双方分组的 L7 每秒请求数
     * @param errors 按调用双方分组的每秒 5xx 请求数
     * @param latency 调用双方的 P95 延迟，单位为毫秒
     * @param sentinel 当前身份范围内用于判断采集状态的序列计数
     * @param l4Edges 按连接双方分组的 L4 每秒发送字节数
     * @param waypoints 时间窗内以 waypoint 身份上报指标的 Pod
     */
    private record TopologyQueries(
            List<PromResult<MeshEdgeLabels>> edges,
            List<PromResult<MeshErrorLabels>> errors,
            List<PromResult<MeshLatencyLabels>> latency,
            List<PromResult<MetricLabels>> sentinel,
            List<PromResult<MeshEdgeLabels>> l4Edges,
            List<PromResult<WaypointPodLabels>> waypoints) { }

    /**
     * 按调用方向聚合服务网格流量，返回参与调用的工作负载和连接。
     *
     * @param clusterId 目标集群标识
     * @param namespace 非空白时仅保留源和目标都属于该命名空间的边
     * @param windowSeconds 统计窗口秒数，非正数使用默认的五分钟
     * @return 当前身份可见的节点、边、统计窗口和采集状态
     * @throws CloudPlatformException 集群不存在或已删除
     * @throws CompletionException 请求总量、5xx 或采集状态查询异步执行失败
     */
    public MeshTopologyResponse meshTopology(String clusterId, String namespace, int windowSeconds) {
        // 先排除不存在或已删除的集群，查询指标时使用集群名称。
        String cluster = clusterName(clusterId);
        int window = windowSeconds > 0 ? windowSeconds : DEFAULT_TOPOLOGY_WINDOW;
        // 携带当前身份并发查询六组指标，待全部完成后再合并样本。
        TopologyQueries queries = queryTopology(cluster, namespace, window);
        // 将代理 Pod 名转换为与边两端一致的工作负载标识，用于标记中转连接和代理节点。
        Set<String> waypoints = waypointIds(queries.waypoints());

        // 按有向端点累加请求总量，作为计算错误率的分母。
        Map<Pair, Double> rps = sumByPair(queries.edges());
        // 5xx 属于请求总量的子集，仅用作错误率的分子。
        Map<Pair, Double> errors = sumByPair(queries.errors());
        // 分位数不能相加，同一端点组合保留最后一个有效的 P95。
        Map<Pair, Double> latency = latencyByPair(queries.latency());
        // 同方向的 L4 字节速率既可附加到 L7 边，也可单独成边。
        Map<Pair, Double> l4Bytes = sumByPair(queries.l4Edges());

        MeshTopologyResponse response = new MeshTopologyResponse();
        response.setWindowSeconds(window);
        // 租户的瞬时序列可能刚消失，窗口内仍有可见边时保留拓扑。平台只按 istio_build 判断。
        boolean visibleTraffic = !rps.isEmpty() || !l4Bytes.isEmpty();
        response.setMeshMetricsAvailable(hasPositive(queries.sentinel()) || (visibleTraffic && client.tenantView()));

        Set<String> nodeIds = new LinkedHashSet<>();
        // 先构建 L7 边，同一方向的 L4 流量合并到这条边上。
        appendL7Edges(response, nodeIds, rps, errors, latency, l4Bytes);
        // 只补充未被 L7 覆盖的连接，保留 waypoint 中转边供前端选择显示。
        appendL4Edges(response, nodeIds, l4Bytes, rps.keySet(), waypoints);
        // 按端点首次出现的顺序生成节点，并标记网关与 waypoint。
        appendNodes(response, nodeIds, waypoints);
        return response;
    }

    /** 六路查询共用调用方身份，仅延迟、L4 和 waypoint 查询允许各自降级。 */
    private TopologyQueries queryTopology(String cluster, String namespace, int window) {
        String filters;
        if (StringUtils.hasText(namespace)) {
            // 两端必须同时匹配，避免把跨命名空间调用计入当前空间内部流量。
            String name = AppMonitorQueries.literal(namespace);
            filters = ",source_workload_namespace=\"" + name + "\",destination_workload_namespace=\"" + name + "\"";
        } else {
            filters = "";
        }
        String span = window + "s";
        // 优先提交不能降级的查询，避免队列紧张时可选结果先占用最后的执行位置。
        try (TopologyQueryBatch batch = new TopologyQueryBatch(topologyPool, topologyTimeout)) {
            CompletableFuture<List<PromResult<MeshEdgeLabels>>> edges = batch.required(() -> client.topology(
                    MetricQuery.MESH_TOPOLOGY_EDGES.sql().formatted(cluster, filters, span), MeshEdgeLabels.class));
            // 5xx 查询失败不能按零错误率处理。
            CompletableFuture<List<PromResult<MeshErrorLabels>>> errors = batch.required(() -> client.topology(
                    MetricQuery.MESH_TOPOLOGY_ERRORS.sql().formatted(cluster, filters, span), MeshErrorLabels.class));
            // 采集状态按集群查询，租户范围由客户端在发送前补充。
            CompletableFuture<List<PromResult<MetricLabels>>> sentinel = batch.required(() -> client.topology(
                    MetricQuery.MESH_TOPOLOGY_SCRAPED.sql().formatted(cluster), MetricLabels.class));
            // 延迟、L4 与 waypoint 缺失时仍保留可用的调用关系，缺少 P95 时不填零。
            CompletableFuture<List<PromResult<MeshLatencyLabels>>> latency = batch.optional("P95", () -> client.topology(
                    MetricQuery.MESH_TOPOLOGY_LATENCY.sql().formatted(cluster, filters, span), MeshLatencyLabels.class));
            CompletableFuture<List<PromResult<MeshEdgeLabels>>> l4 = batch.optional("L4", () -> client.topology(
                    MetricQuery.MESH_TOPOLOGY_L4_EDGES.sql().formatted(cluster, filters, span), MeshEdgeLabels.class));
            // waypoint 可能跨命名空间代理，仍由租户选择器限制两端的归属。
            CompletableFuture<List<PromResult<WaypointPodLabels>>> waypoints = batch.optional("waypoint",
                    () -> client.topology(MetricQuery.MESH_TOPOLOGY_WAYPOINTS.sql().formatted(cluster, span),
                            WaypointPodLabels.class));
            batch.await(edges, errors, sentinel, latency, l4, waypoints);
            return new TopologyQueries(edges.join(), errors.join(), latency.join(), sentinel.join(),
                    l4.join(), waypoints.join());
        }
    }

    /** 按源和目标合并请求或字节速率，保留每对端点首次出现的顺序。 */
    private <T extends MeshEdgeLabels> Map<Pair, Double> sumByPair(List<PromResult<T>> rows) {
        Map<Pair, Double> totals = new LinkedHashMap<>();
        for (PromResult<T> row : rows) {
            // 缺少有效工作负载或数值的样本不参与累加，也不产生新的边。
            Pair pair = pairOf(row.getMetric());
            Double value = instantValue(row);
            if (pair != null && value != null) {
                totals.merge(pair, value, Double::sum);
            }
        }
        return totals;
    }

    /** P95 已由 Thanos 计算，无效样本不能覆盖已有的有效分位数。 */
    private Map<Pair, Double> latencyByPair(List<PromResult<MeshLatencyLabels>> rows) {
        Map<Pair, Double> latency = new LinkedHashMap<>();
        for (PromResult<MeshLatencyLabels> row : rows) {
            Pair pair = pairOf(row.getMetric());
            // 空闲窗口可能返回 NaN，缺少有效样本时保留空值。
            Double value = instantValue(row);
            if (pair != null && value != null) {
                latency.put(pair, value);
            }
        }
        return latency;
    }

    /** 每对端点生成一条 L7 边，只有错误或延迟样本时不单独生成边。 */
    private void appendL7Edges(MeshTopologyResponse response, Set<String> nodeIds, Map<Pair, Double> rps,
                               Map<Pair, Double> errors, Map<Pair, Double> latency, Map<Pair, Double> l4Bytes) {
        for (Map.Entry<Pair, Double> entry : rps.entrySet()) {
            Pair pair = entry.getKey();
            double total = entry.getValue();
            double errorRps = errors.getOrDefault(pair, 0.0);
            MeshTopologyResponse.MeshEdge edge = new MeshTopologyResponse.MeshEdge();
            edge.setSource(pair.source());
            edge.setTarget(pair.target());
            edge.setLevel(L7);
            edge.setRps(total);
            // 请求总量已包含 5xx。即使总量为零也保留该边，错误率按零返回。
            edge.setErrorRate(total > 0 ? errorRps / total : 0.0);
            edge.setP95Ms(latency.get(pair));
            edge.setBytesPerSec(l4Bytes.get(pair));
            response.getEdges().add(edge);
            nodeIds.add(pair.source());
            nodeIds.add(pair.target());
        }
    }

    /** 仅有 L4 的连接只有字节速率，请求量和错误率按接口约定填零，延迟为空。 */
    private void appendL4Edges(MeshTopologyResponse response, Set<String> nodeIds, Map<Pair, Double> l4Bytes,
                               Set<Pair> l7Pairs, Set<String> waypoints) {
        for (Map.Entry<Pair, Double> entry : l4Bytes.entrySet()) {
            Pair pair = entry.getKey();
            // 同向流量已经合并到 L7 边，反向连接仍需单独判断。
            if (l7Pairs.contains(pair)) {
                continue;
            }
            MeshTopologyResponse.MeshEdge edge = new MeshTopologyResponse.MeshEdge();
            edge.setSource(pair.source());
            edge.setTarget(pair.target());
            edge.setLevel(L4);
            // 任一端是 waypoint 时标记为中转连接，由前端按开关决定是否显示。
            edge.setWaypointHop(waypoints.contains(pair.source()) || waypoints.contains(pair.target()));
            edge.setRps(0);
            edge.setErrorRate(0);
            edge.setP95Ms(null);
            edge.setBytesPerSec(entry.getValue());
            response.getEdges().add(edge);
            nodeIds.add(pair.source());
            nodeIds.add(pair.target());
        }
    }

    /** 只为已生成的边创建节点，以命名空间区分同名工作负载。 */
    private void appendNodes(MeshTopologyResponse response, Set<String> nodeIds, Set<String> waypoints) {
        for (String id : nodeIds) {
            int slash = id.indexOf('/');
            MeshTopologyResponse.MeshNode node = new MeshTopologyResponse.MeshNode();
            node.setId(id);
            node.setNamespace(id.substring(0, slash));
            node.setWorkload(id.substring(slash + 1));
            // 沿用入口命名空间判定网关，代理身份独立按 waypoint 名单匹配。
            node.setGateway(INGRESS_NAMESPACE.equals(node.getNamespace()));
            node.setWaypoint(waypoints.contains(id));
            response.getNodes().add(node);
        }
    }

    /** Deployment 管的 Pod 名 = {@code <工作负载>-<pod-template-hash>-<5 位随机>}；waypoint 都是 Deployment。 */
    private static final Pattern DEPLOYMENT_POD_SUFFIX =
            Pattern.compile("-[a-z0-9]{1,10}-[a-z0-9]{5}$");

    /** waypoint Pod → `命名空间/工作负载` id（与边两端同口径）。名字不像 Deployment Pod 的丢弃，不猜。 */
    private Set<String> waypointIds(List<PromResult<WaypointPodLabels>> rows) {
        Set<String> ids = new LinkedHashSet<>();
        for (PromResult<WaypointPodLabels> r : rows == null ? List.<PromResult<WaypointPodLabels>>of() : rows) {
            WaypointPodLabels l = r.getMetric();
            if (l == null || !StringUtils.hasText(l.getNamespace()) || !StringUtils.hasText(l.getPod())) {
                continue;
            }
            Matcher m = DEPLOYMENT_POD_SUFFIX.matcher(l.getPod());
            if (m.find()) {
                ids.add(l.getNamespace() + "/" + l.getPod().substring(0, m.start()));
            }
        }
        return ids;
    }

    /** 标签 → 边两端；标签缺失或落在 `unknown` 上时返回 null（该行丢弃，不编造节点）。 */
    private Pair pairOf(MeshEdgeLabels l) {
        if (l == null || !StringUtils.hasText(l.getSourceWorkload()) || !StringUtils.hasText(l.getDestinationWorkload())) {
            return null;
        }
        if (UNKNOWN_WORKLOAD.equals(l.getSourceWorkload()) || UNKNOWN_WORKLOAD.equals(l.getDestinationWorkload())) {
            return null;
        }
        return new Pair(idOf(l.getSourceNamespace(), l.getSourceWorkload()),
                idOf(l.getDestinationNamespace(), l.getDestinationWorkload()));
    }

    private String idOf(String namespace, String workload) {
        return (StringUtils.hasText(namespace) ? namespace : "unknown") + "/" + workload;
    }

    /** 即时查询的 value → 数值；缺失/NaN/Inf 返回 null。 */
    private Double instantValue(PromResult<?> r) {
        if (r == null || r.getValue() == null || r.getValue().size() < 2) {
            return null;
        }
        double v = parseDouble(r.getValue().get(1));
        return (Double.isNaN(v) || Double.isInfinite(v)) ? null : v;
    }

    /** 在当前身份可见的哨兵结果中，任一有效计数大于零即标记为可用。 */
    private boolean hasPositive(List<PromResult<MetricLabels>> rows) {
        if (rows == null) {
            return false;
        }
        for (PromResult<MetricLabels> r : rows) {
            Double v = instantValue(r);
            if (v != null && v > 0) {
                return true;
            }
        }
        return false;
    }

    // ===== 节点底层调用 / 转换 =====

    /** 节点区间查询（固定 step）。 */
    private List<PromResult<MetricLabels>> queryNode(String sql, NodeMetricsRequest req) {
        return client.queryRange(sql, req.getStart(), req.getEnd(), STEP, MetricLabels.class);
    }

    /** 命名空间区间查询（固定 step）。 */
    private List<PromResult<MetricLabels>> queryNamespace(String sql, NamespaceMetricsRequest req) {
        return client.queryRange(sql, req.getStart(), req.getEnd(), STEP, MetricLabels.class);
    }

    /** 集群区间查询（固定 step）。 */
    private List<PromResult<MetricLabels>> queryCluster(String sql, ClusterMetricsRequest req) {
        return client.queryRange(sql, req.getStart(), req.getEnd(), STEP, MetricLabels.class);
    }

    /** 只带 start/end 的区间查询（中间件实例维度：请求体里没有可套用的维度 DTO）。 */
    private List<PromResult<MetricLabels>> queryAt(String sql, long start, long end) {
        return client.queryRange(sql, start, end, STEP, MetricLabels.class);
    }

    /** 集群 by(namespace) 区间查询（读 namespace 标签作图例）。 */
    private List<PromResult<NamespaceLabels>> queryClusterByNs(String sql, ClusterMetricsRequest req) {
        return client.queryRange(sql, req.getStart(), req.getEnd(), STEP, NamespaceLabels.class);
    }

    /** by(namespace) 行 → 一序列一行（图例 = 命名空间名，与明细表行对齐）；缺标签落 "unknown"（同 groupByDevice）。 */
    private List<MetricSeries> seriesByNamespace(List<PromResult<NamespaceLabels>> rows) {
        List<MetricSeries> out = new ArrayList<>();
        if (rows == null) {
            return out;
        }
        for (PromResult<NamespaceLabels> r : rows) {
            String ns = (r.getMetric() != null && StringUtils.hasText(r.getMetric().getNamespace()))
                    ? r.getMetric().getNamespace() : "unknown";
            MetricSeries s = new MetricSeries();
            s.setLegend(ns);
            s.setPoints(pointsOf(r));
            out.add(s);
        }
        return out;
    }

    /** 按 device label 归并（disk by(device)）；无 device 的落 "unknown"。 */
    private Map<String, List<MetricPoint>> groupByDevice(List<PromResult<DeviceLabels>> rows) {
        Map<String, List<MetricPoint>> out = new LinkedHashMap<>();
        if (rows == null) {
            return out;
        }
        for (PromResult<DeviceLabels> r : rows) {
            String dev = (r.getMetric() != null && StringUtils.hasText(r.getMetric().getDevice()))
                    ? r.getMetric().getDevice() : "unknown";
            out.computeIfAbsent(dev, k -> new ArrayList<>()).addAll(pointsOf(r));
        }
        return out;
    }

    /** 单条 PromResult 的 values → 点序列（跳过 NaN/Inf）。 */
    private List<MetricPoint> pointsOf(PromResult<?> row) {
        List<MetricPoint> pts = new ArrayList<>();
        if (row == null || row.getValues() == null) {
            return pts;
        }
        for (List<String> sample : row.getValues()) {
            if (sample == null || sample.size() < 2) {
                continue;
            }
            double v = parseDouble(sample.get(1));
            // 跳过非有限值，保留采样缺口，避免把缺失数据当成零用量。
            if (Double.isNaN(v) || Double.isInfinite(v)) {
                continue;
            }
            MetricPoint p = new MetricPoint();
            p.setTs((long) parseDouble(sample.get(0)));
            p.setValue(v);
            pts.add(p);
        }
        return pts;
    }

    /** 即时查询取第一个值（vector）；无数据/NaN/Inf 返回 null。 */
    private Double firstInstant(String sql) {
        List<PromResult<MetricLabels>> rows = client.query(sql, null, MetricLabels.class);
        if (rows == null || rows.isEmpty() || rows.get(0).getValue() == null || rows.get(0).getValue().size() < 2) {
            return null;
        }
        double v = parseDouble(rows.get(0).getValue().get(1));
        return (Double.isNaN(v) || Double.isInfinite(v)) ? null : v;
    }

    // ===== 工作负载 pod-owner 解析（CPU/MEMORY/NETWORK 共用：Deployment→ReplicaSet 归并）=====

    /** kube_pod_owner 查询参数：owner_kind + owner_name 正则。 */
    private String workloadSql(MetricQuery query, WorkloadMetricsRequest req, Owner owner) {
        return query.sql().formatted(AppMonitorQueries.literal(clusterName(req.getClusterId())),
                AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(owner.kind()),
                AppMonitorQueries.literal(owner.nameRegex()));
    }

    /**
     * 按资源种类与名称模式匹配工作负载。
     *
     * @param kind 所属资源类型
     * @param nameRegex 匹配所属资源名称的正则表达式
     */
    private record Owner(String kind, String nameRegex) { }

    /**
     * 解析工作负载的 pod-owner：
     * <ul>
     *   <li>Deployment：pod 实际归其 ReplicaSet 管（owner_kind=ReplicaSet），先列出该 Deployment
     *       名下所有 RS，把 RS 名用 '|' 拼成 owner_name 正则；</li>
     *   <li>StatefulSet / DaemonSet：pod 直接归其所有，owner_kind=PascalCase(kind)、owner_name=工作负载名。</li>
     * </ul>
     */
    private Owner resolveOwner(WorkloadMetricsRequest req) {
        String kind = pascalKind(req.getKind());
        if ("Deployment".equals(kind)) {
            return new Owner("ReplicaSet", listReplicaSetNames(req));
        }
        return new Owner(kind, req.getName());
    }

    /** deployment→Deployment / statefulset→StatefulSet / daemonset→DaemonSet（owner_kind 用 K8s 原生 PascalCase）。 */
    private String pascalKind(String kind) {
        if (!StringUtils.hasText(kind)) {
            return "";
        }
        return switch (kind.toLowerCase()) {
            case "deployment" -> "Deployment";
            case "statefulset" -> "StatefulSet";
            case "daemonset" -> "DaemonSet";
            default -> Character.toUpperCase(kind.charAt(0)) + kind.substring(1);
        };
    }

    /**
     * 列出该 Deployment 名下所有 ReplicaSet，名字用 '|' 拼成 owner_name 正则。
     * 查不到时退回 deploy 名（正则仍合法，查询返回空序列而非报错）。
     */
    private String listReplicaSetNames(WorkloadMetricsRequest req) {
        WorkloadDTO d = new WorkloadDTO();
        d.setName(req.getName());
        d.setTenantId(req.getTenantId());
        d.setClusterId(req.getClusterId());
        d.setNamespace(req.getNamespace());

        WorkloadDTO workloadDTO = resourceClient.get(d);
        Map<String, String> matchSelector = workloadDTO.getSelector();

        String labelSelector = matchSelector.entrySet().stream()
                .map(e -> e.getKey() + "=" + e.getValue())
                .collect(Collectors.joining(","));

        ReplicaSetDTO q = new ReplicaSetDTO();
        q.setClusterId(req.getClusterId());
        q.setNamespace(req.getNamespace());
        q.setTenantId(req.getTenantId());
        q.setLabelSelector(labelSelector);
        String regex = resourceClient.list(q).stream()
                .map(ReplicaSetDTO::getName)
                .filter(StringUtils::hasText)
                .collect(Collectors.joining("|"));
        return StringUtils.hasText(regex) ? regex : req.getName();
    }

    // ===== 底层机械调用 / 转换（不含"拼哪条 SQL、怎么填参"的业务逻辑）=====

    /** 执行一条已拼好的 sql（固定 step + 空标签类型）。 */
    private List<PromResult<MetricLabels>> query(String sql, WorkloadMetricsRequest req) {
        return client.queryRange(sql, req.getStart(), req.getEnd(), STEP, MetricLabels.class);
    }

    /** clusterId → 人类可读集群名（= cluster_name 标签值）。 */
    // ===== 入口灰度对比（即时查询，按 destination_service_name 拆两列）=====

    /**
     * stable / canary 两个 Service 的网关侧指标即时值。外层 key {@code stable} / {@code canary}；
     * 内层 HTTP 为 rps / errorRate / p50 / p99，TCP 为 cps / bytes；查不到（含 NaN、总量为 0 的错误率）为 null。
     */
    /** 灰度指标来源：经 waypoint 的集群内调用 */
    public static final String REPORTER_WAYPOINT = "waypoint";
    /** 灰度指标来源：网关进来的（本集群 ambient 下只有网关以 source 身份上报） */
    public static final String REPORTER_GATEWAY = "source";

    /**
     * 对比灰度发布的指标数据。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public Map<String, Map<String, Double>> canaryCompare(String clusterId, String namespace, String stableSvc,
                                                          String canarySvc, String window, boolean tcp,
                                                          String reporter) {
        String cluster = clusterName(clusterId);
        String names = stableSvc + "|" + canarySvc;   // 对象名是 DNS 标签，没有正则元字符
        Function<MetricQuery, Map<String, Double>> run = q -> byService(client.query(
                String.format(q.sql(), cluster, namespace, names, window, reporter), null,
                DestinationWorkloadLabels.class));
        Map<String, Map<String, Double>> out = new LinkedHashMap<>();
        if (tcp) {
            Map<String, Double> cps = run.apply(MetricQuery.CANARY_TCP_CONNECTIONS);
            Map<String, Double> bytes = run.apply(MetricQuery.CANARY_TCP_BYTES);
            for (String[] v : new String[][]{{"stable", stableSvc}, {"canary", canarySvc}}) {
                Map<String, Double> m = new LinkedHashMap<>();
                m.put("cps", cps.get(v[1]));
                m.put("bytes", bytes.get(v[1]));
                out.put(v[0], m);
            }
            return out;
        }
        Map<String, Double> rps = run.apply(MetricQuery.CANARY_REQUESTS);
        Map<String, Double> errors = run.apply(MetricQuery.CANARY_ERRORS);
        Map<String, Double> p50 = run.apply(MetricQuery.CANARY_LATENCY_P50);
        Map<String, Double> p99 = run.apply(MetricQuery.CANARY_LATENCY_P99);
        for (String[] v : new String[][]{{"stable", stableSvc}, {"canary", canarySvc}}) {
            Double total = rps.get(v[1]);
            Double err = errors.get(v[1]);
            Map<String, Double> m = new LinkedHashMap<>();
            m.put("rps", total);
            // 有流量但没有 5xx 序列 = 0 错误；没有流量 = 无从算起
            m.put("errorRate", total == null || total <= 0 ? null : (err == null ? 0.0 : err / total));
            m.put("p50", p50.get(v[1]));
            m.put("p99", p99.get(v[1]));
            out.put(v[0], m);
        }
        return out;
    }

    private Map<String, Double> byService(List<PromResult<DestinationWorkloadLabels>> rows) {
        Map<String, Double> out = new HashMap<>();
        for (PromResult<DestinationWorkloadLabels> r
                : rows == null ? List.<PromResult<DestinationWorkloadLabels>>of() : rows) {
            Double v = instantValue(r);
            if (v != null && r.getMetric() != null && r.getMetric().getWorkload() != null) {
                out.merge(r.getMetric().getWorkload(), v, Double::sum);
            }
        }
        return out;
    }

    private String clusterName(String clusterId) {
        K8sCluster c = clusterMapper.selectByPrimaryKey(clusterId);
        if (c == null || c.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        }
        return c.getClusterName();
    }

    /** sum() 无 by → 至多一条序列；取第一条的 values（不读 metric）。 */
    private MetricSeries toSeries(String legend, List<PromResult<MetricLabels>> rows) {
        MetricSeries s = new MetricSeries();
        s.setLegend(legend);
        List<MetricPoint> points = new ArrayList<>();
        if (rows != null && !rows.isEmpty() && rows.get(0).getValues() != null) {
            for (List<String> sample : rows.get(0).getValues()) {
                if (sample == null || sample.size() < 2) {
                    continue;
                }
                double v = parseDouble(sample.get(1));
                if (Double.isNaN(v) || Double.isInfinite(v)) {
                    continue; // 无数据点（+Inf / NaN）跳过
                }
                MetricPoint p = new MetricPoint();
                p.setTs((long) parseDouble(sample.get(0)));
                p.setValue(v);
                points.add(p);
            }
        }
        s.setPoints(points);
        return s;
    }

    private double parseDouble(String s) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }
}

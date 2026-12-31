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
 * 按资源范围解析查询条件，调用 Thanos 并将结果转换为指标曲线或即时值。
 * Pod 和工作负载查询使用集群名与命名空间，节点查询使用采集目标的实例地址。
 * 网格拓扑和灰度对比还需要按查询返回的标签区分各个工作负载。
 */
@Slf4j
@Service
public class MetricsService implements AutoCloseable {

    /** 区间查询的采样步长，单位为秒。各指标的速率计算窗口由 PromQL 模板单独指定。 */
    private static final int STEP = 15;

    private final K8sClusterMapper clusterMapper;
    private final ThanosQueryClient client;
    /** 通用 k8s-server 资源 client：Deployment 指标需先列出其名下 ReplicaSet（见 {@link #resolveOwner}）。 */
    private final K8sClient resourceClient;
    private final ThreadPoolExecutor topologyPool;
    private final Duration topologyTimeout;

    /**
     * 为网格拓扑查询配置 24 个工作线程和 24 个排队位置。每批查询共享 8 秒时限，排队时间计入其中。
     *
     * @param clusterMapper 将集群标识解析为指标中的集群名称
     * @param client 执行 Thanos 指标查询
     * @param resourceClient 查询工作负载及其关联资源
     */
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

    // Pod 指标按集群名、命名空间和 Pod 名选择采样序列。

    /** 查询 Pod 的 CPU 指标。 */
    public MetricSeriesResponse podCpu(WorkloadMetricsRequest req) {
        String sql = String.format(MetricQuery.POD_CPU_USED.sql(), clusterName(req.getClusterId()), AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName()));
        // 汇总各容器在每个采样点前两分钟的平均 CPU 用量，按 Pod 返回一条曲线。
        return new MetricSeriesResponse("核", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询 Pod 内存指标序列。 */
    public MetricSeriesResponse podMemory(WorkloadMetricsRequest req) {
        String sql = String.format(MetricQuery.POD_MEMORY_USED.sql(),
                clusterName(req.getClusterId()), AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName()));
        // 汇总 Pod 内容器的内存工作集，排除名为 POD 的基础容器。
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询 Pod 网络指标序列。 */
    public MetricSeriesResponse podNetwork(WorkloadMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 收发方向由两个指标名区分。两条查询使用相同的 Pod 范围，汇总所有网卡。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", query(String.format(MetricQuery.POD_NETWORK_RECEIVE.sql(), c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req)),
                toSeries("TX", query(String.format(MetricQuery.POD_NETWORK_TRANSMIT.sql(), c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req))));
    }

    /** 查询 Pod 磁盘指标序列。 */
    public MetricSeriesResponse podDisk(WorkloadMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 读写查询分别使用对应的文件系统计数器，保留设备过滤条件。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("读", query(String.format(MetricQuery.POD_DISK_READ.sql(),  c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req)),
                toSeries("写", query(String.format(MetricQuery.POD_DISK_WRITE.sql(),  c, AppMonitorQueries.literal(req.getNamespace()), AppMonitorQueries.literal(req.getName())), req))));
    }

    // 工作负载的 CPU、内存、网络和磁盘查询共用 Pod 属主条件。
    // Deployment 通过 ReplicaSet 管理 Pod，查询前先按选择器找出对应的 ReplicaSet 名称。

    /**
     * 按 Pod 的直接属主聚合工作负载的 CPU 用量。Deployment 先按标签选择器查找 ReplicaSet，再按其名称匹配。
     *
     * @param req 目标集群、命名空间、工作负载和查询时段
     * @return 以核为单位的 CPU 用量时间序列
     * @throws CloudPlatformException 目标集群不存在或已删除
     */
    public MetricSeriesResponse workloadCpu(WorkloadMetricsRequest req) {
        // Deployment 需先查找关联的 ReplicaSet，其他工作负载直接使用自己的名称。
        Owner o = resolveOwner(req);
        // 用 Pod 的直接属主和所属命名空间限定 CPU 聚合范围。
        String sql = workloadSql(MetricQuery.WORKLOAD_CPU_USED, req, o);
        // 将聚合结果转换为单条用量曲线，CPU 以核为单位。
        return new MetricSeriesResponse("核", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询工作负载内存指标序列。 */
    public MetricSeriesResponse workloadMemory(WorkloadMetricsRequest req) {
        // 先确定 Pod 的直接属主，避免用 Deployment 名称直接匹配 Pod 控制器。
        Owner o = resolveOwner(req);
        // 用同一属主的名称表达式汇总工作负载下的内存使用量。
        String sql = workloadSql(MetricQuery.WORKLOAD_MEMORY_USED, req, o);
        // 将查询结果作为一条按字节计的内存曲线返回。
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", query(sql, req))));
    }

    /** 查询工作负载网络指标序列。 */
    public MetricSeriesResponse workloadNetwork(WorkloadMetricsRequest req) {
        // 一次解析 Pod 归属，接收和发送使用相同的工作负载范围。
        Owner o = resolveOwner(req);
        // 接收与发送查询复用同一组直接属主，避免对同一个 Deployment 重复查询 ReplicaSet。
        String rx = workloadSql(MetricQuery.WORKLOAD_NETWORK_RECEIVE, req, o);
        // 发送方向使用独立的发送量模板，沿用接收方向的属主条件。
        String tx = workloadSql(MetricQuery.WORKLOAD_NETWORK_TRANSMIT, req, o);
        // 两次查询分别生成 RX 和 TX 曲线，不合并收发方向的流量。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", query(rx, req)),
                toSeries("TX", query(tx, req))));
    }

    /** 查询工作负载磁盘指标序列。 */
    public MetricSeriesResponse workloadDisk(WorkloadMetricsRequest req) {
        // 先确定参与磁盘统计的 Pod 属主，读写查询共用这次解析结果。
        Owner o = resolveOwner(req);
        // 按选定属主聚合读取速率。
        String read = workloadSql(MetricQuery.WORKLOAD_DISK_READ, req, o);
        // 写入速率沿用相同的属主筛选，单独使用写入指标。
        String write = workloadSql(MetricQuery.WORKLOAD_DISK_WRITE, req, o);
        // 读写结果分别转成字节每秒的曲线，保持先读后写的顺序。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("读", query(read, req)),
                toSeries("写", query(write, req))));
    }

    // ===== 中间件实例维度（%s = clusterName, namespace, pod 名正则）=====
    /**
     * 同一实例可能包含多个工作负载，例如 Elasticsearch 和 Kibana。按单一属主聚合会漏掉部分 Pod，
     * 因此使用调用方提供的 Pod 名称正则汇总整个实例的资源用量。
     * 业务指标由调用方按产品定义另行查询。
     *
     * @param clusterId 实例所在集群的标识
     * @param namespace 实例所在的命名空间
     * @param podRegex 匹配该实例全部目标 Pod 的名称正则表达式
     * @param start 查询起点，Unix 时间戳，单位为秒
     * @param end 查询终点，Unix 时间戳，单位为秒
     * @return CPU、内存、网络和磁盘指标，业务指标列表为空
     * @throws CloudPlatformException 目标集群不存在或已删除
     */
    public MiddlewareMetricsResponse middlewareInstance(
            String clusterId, String namespace, String podRegex, long start, long end) {
        String c = clusterName(clusterId);
        // 四类基础指标共用实例的 Pod 匹配条件和时间范围，业务指标在外层单独补充。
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
        // 将实例的集群名、命名空间和 Pod 表达式代入产品指标模板，单位由产品配置提供。
        return new MetricSeriesResponse(unit, List.of(toSeries("用量",
                queryAt(String.format(query, c, namespace, podRegex), start, end))));
    }

    // ===== 节点维度（%s = instance，形如 "<internalIp>:9100"）=====

    /** 查询节点的 CPU 指标。 */
    public MetricSeriesResponse nodeCpu(NodeMetricsRequest req) {
        String sql = String.format(MetricQuery.NODE_CPU_USED.sql(), req.getInstance());
        // 查询用五分钟平均空闲率换算出的 CPU 使用率，样本已经是百分数。
        return new MetricSeriesResponse("%", List.of(toSeries("使用率", queryNode(sql, req))));
    }

    /** 查询节点内存指标序列。 */
    public MetricSeriesResponse nodeMemory(NodeMetricsRequest req) {
        String i = req.getInstance();
        // 各内存分项独立查询并保留各自的图例，便于区分已用、缓存、缓冲和空闲内存。
        return new MetricSeriesResponse("字节", List.of(
                toSeries("Used", queryNode(String.format(MetricQuery.NODE_MEMORY_USED.sql(), i, i), req)),
                toSeries("Cached", queryNode(String.format(MetricQuery.NODE_MEMORY_CACHED.sql(), i), req)),
                toSeries("Buffers", queryNode(String.format(MetricQuery.NODE_MEMORY_BUFFERS.sql(), i), req)),
                toSeries("Free", queryNode(String.format(MetricQuery.NODE_MEMORY_FREE.sql(), i), req))));
    }

    /** 查询节点网络指标序列。 */
    public MetricSeriesResponse nodeNetwork(NodeMetricsRequest req) {
        String i = req.getInstance();
        // 使用同一个节点实例分别查询接收和发送速率，返回独立的 RX 和 TX 曲线。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", queryNode(String.format(MetricQuery.NODE_NETWORK_RECEIVE.sql(), i), req)),
                toSeries("TX", queryNode(String.format(MetricQuery.NODE_NETWORK_TRANSMIT.sql(), i), req))));
    }

    /** 磁盘按设备拆线：读/写各一条，图例 = "<device> 读" / "<device> 写"。 */
    public MetricSeriesResponse nodeDisk(NodeMetricsRequest req) {
        String i = req.getInstance();
        // 磁盘读取查询保留设备标签，后续逐设备构造曲线。
        List<PromResult<DeviceLabels>> read = client.queryRange(
                String.format(MetricQuery.NODE_DISK_READ.sql(), i), req.getStart(), req.getEnd(), STEP, DeviceLabels.class);
        // 写入查询使用相同的采样区间和步长，返回的设备集合可能不同。
        List<PromResult<DeviceLabels>> write = client.queryRange(
                String.format(MetricQuery.NODE_DISK_WRITE.sql(), i), req.getStart(), req.getEnd(), STEP, DeviceLabels.class);
        // 按设备标签整理读取样本，缺少设备名的归到 unknown。
        Map<String, List<MetricPoint>> readByDev = groupByDevice(read);
        // 写入样本独立分组，随后按两组设备名的并集补齐缺失方向的空曲线。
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
            // 不同采集器使用的主机标签大小写不同，按顺序尝试，避免累计同一设备的重复读数。
            ArrayList<NodeGpuDTO.DeviceMemory> devices = new ArrayList<NodeGpuDTO.DeviceMemory>();
            long now = Instant.now().getEpochSecond();
            for (String hostLabel : List.of("Hostname", "hostname")) {
                // 针对两种主机标签分别限定节点名称，读取最近两分钟的原始样本。
                String sql = "{" + labels + "," + hostLabel + "=" + promString(node) + "}[2m]";
                // 用即时查询取原始区间向量，保留采集时间供判断样本新旧。
                List<PromResult<GpuMemorySamples.Labels>> rows =
                        client.monitor(sql, now - 120, now, 15, true, GpuMemorySamples.Labels.class);
                // 结合容器绑定信息选取设备样本，已有可用结果就不再查询另一种标签。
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
        // 汇总命名空间内各 Pod 的 CPU 用量，返回一条曲线，空结果保留图例。
        return new MetricSeriesResponse("核", List.of(toSeries("用量", queryNamespace(sql, req))));
    }

    /** 查询命名空间内存指标序列。 */
    public MetricSeriesResponse namespaceMemory(NamespaceMetricsRequest req) {
        String sql = String.format(MetricQuery.NAMESPACE_MEMORY_USED.sql(), clusterName(req.getClusterId()), AppMonitorQueries.literal(req.getNamespace()));
        // 将空间内的容器工作集合计为一条内存曲线，不再按 Pod 拆分。
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", queryNamespace(sql, req))));
    }

    /** 查询命名空间网络指标序列。 */
    public MetricSeriesResponse namespaceNetwork(NamespaceMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 接收和发送各用对应的指标模板，集群、命名空间和查询区间保持一致。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", queryNamespace(String.format(MetricQuery.NAMESPACE_NETWORK_RECEIVE.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req)),
                toSeries("TX", queryNamespace(String.format(MetricQuery.NAMESPACE_NETWORK_TRANSMIT.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req))));
    }

    /** 查询命名空间磁盘指标序列。 */
    public MetricSeriesResponse namespaceDisk(NamespaceMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 将同一命名空间的磁盘读写速率分成两条曲线，分别保留读写方向。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("读", queryNamespace(String.format(MetricQuery.NAMESPACE_DISK_READ.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req)),
                toSeries("写", queryNamespace(String.format(MetricQuery.NAMESPACE_DISK_WRITE.sql(), c, AppMonitorQueries.literal(req.getNamespace())), req))));
    }

    // ===== 集群维度（占位符 = clusterName；无 ns 过滤 = 全集群聚合）=====
    // 集群概览的「实时 used」口径。used 不碰 K8s 列表 —— 集群概览的 allocatable/allocated 来自
    // k8s-core 聚合快照，used 来自 Thanos，两个平面在展示层拼成三口径（spec §5.4）。

    /**
     * 按集群汇总 Thanos 中的 CPU 实际用量。可分配量和已分配量由集群概览另行获取。
     *
     * @param req 目标集群和查询时段
     * @return 以核为单位的 CPU 实际用量时间序列
     * @throws CloudPlatformException 目标集群不存在或已删除
     */
    public MetricSeriesResponse clusterCpu(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_CPU_USED.sql(), clusterName(req.getClusterId()));
        // 按集群汇总容器实际消耗的 CPU，曲线不包含资源申请值。
        return new MetricSeriesResponse("核", List.of(toSeries("用量", queryCluster(sql, req))));
    }

    /** 查询集群内存指标序列。 */
    public MetricSeriesResponse clusterMemory(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_MEMORY_USED.sql(), clusterName(req.getClusterId()));
        // 按集群汇总所有命名空间的容器内存工作集，只返回一条总量曲线。
        return new MetricSeriesResponse("字节", List.of(toSeries("用量", queryCluster(sql, req))));
    }

    /** 各命名空间的 CPU 用量：一条序列 = 一个命名空间，图例 = 命名空间名（与明细表行对齐）。 */
    public MetricSeriesResponse clusterCpuByNamespace(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_CPU_USED_BY_NS.sql(), clusterName(req.getClusterId()));
        // 按命名空间标签拆分 CPU 曲线，缺少标签的结果使用 unknown 图例。
        return new MetricSeriesResponse("核", seriesByNamespace(queryClusterByNs(sql, req)));
    }

    /** 各命名空间的内存用量（字节）：同 {@link #clusterCpuByNamespace}。 */
    public MetricSeriesResponse clusterMemoryByNamespace(ClusterMetricsRequest req) {
        String sql = String.format(MetricQuery.CLUSTER_MEMORY_USED_BY_NS.sql(), clusterName(req.getClusterId()));
        // 保留命名空间维度的内存序列，便于与明细中的命名空间逐一对照。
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
                // 每个集群只累加本租户在该集群获配的命名空间，同名空间不能跨集群复用。
                addTenantPoints(client.queryRange(sql, start, end, STEP, NamespaceLabels.class), wanted, sums);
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

    /** 先按本集群的分配过滤，再把不同序列中同一时间戳的观测相加。 */
    private void addTenantPoints(List<PromResult<NamespaceLabels>> rows, Set<String> wanted, Map<Long, Double> sums) {
        for (PromResult<NamespaceLabels> r : rows) {
            String ns = (r.getMetric() != null && StringUtils.hasText(r.getMetric().getNamespace()))
                    ? r.getMetric().getNamespace() : "unknown";
            if (!wanted.contains(ns)) {
                continue;
            }
            for (MetricPoint p : pointsOf(r)) {
                sums.merge(p.getTs(), p.getValue(), Double::sum);
            }
        }
    }

    /** 集群网络 IO（字节/秒，RX/TX）。与命名空间级同形，只是去掉了 namespace 过滤（netns 在 pod 级）。 */
    public MetricSeriesResponse clusterNetwork(ClusterMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 在同一集群内分别汇总接收和发送速率，避免把两个方向相加。
        return new MetricSeriesResponse("字节/秒", List.of(
                toSeries("RX", queryCluster(String.format(MetricQuery.CLUSTER_NETWORK_RECEIVE.sql(), c), req)),
                toSeries("TX", queryCluster(String.format(MetricQuery.CLUSTER_NETWORK_TRANSMIT.sql(), c), req))));
    }

    /** 集群磁盘 IO（字节/秒，读/写）。与命名空间级同形，设备过滤沿用 `device=~"/dev/dm-.*"`。 */
    public MetricSeriesResponse clusterDisk(ClusterMetricsRequest req) {
        String c = clusterName(req.getClusterId());
        // 集群磁盘用量保留读写两个方向，分别查询后按读、写顺序展示。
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
            // 平台查集群的 istio_build，租户请求由客户端改查两端均属于该租户的流量序列。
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

    /** 仅识别符合 Deployment Pod 命名格式的后缀，用于从 waypoint Pod 名提取工作负载名。 */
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

    // CPU、内存、网络和磁盘查询均按 Pod 的直接属主聚合。

    /** kube_pod_owner 查询参数：owner_kind + owner_name 正则。 */
    private String workloadSql(MetricQuery query, WorkloadMetricsRequest req, Owner owner) {
        // 将集群 ID 解析为监控标签中的集群名，再转义命名空间和属主条件填入查询模板。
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
     * 根据工作负载类型确定 {@code kube_pod_owner} 的匹配条件。
     * Deployment 按其 ReplicaSet 名称匹配，StatefulSet 和 DaemonSet 直接使用自身名称。
     */
    private Owner resolveOwner(WorkloadMetricsRequest req) {
        String kind = pascalKind(req.getKind());
        if ("Deployment".equals(kind)) {
            // Deployment 通过 ReplicaSet 间接控制 Pod，查询条件要使用 ReplicaSet 的类型和名称。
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
     * 用 Deployment 的标签选择器查询 ReplicaSet，将非空名称拼成属主名称正则。
     * 未取得有效名称时，沿用 Deployment 名称作为 ReplicaSet 的匹配条件。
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
        // 在原租户、集群和命名空间内按 Deployment 选择器查询 ReplicaSet，合并非空名称。
        String regex = resourceClient.list(q).stream()
                .map(ReplicaSetDTO::getName)
                .filter(StringUtils::hasText)
                .collect(Collectors.joining("|"));
        return StringUtils.hasText(regex) ? regex : req.getName();
    }

    /** 使用请求的时间范围和固定采样步长查询 Pod 或工作负载的汇总序列。 */
    private List<PromResult<MetricLabels>> query(String sql, WorkloadMetricsRequest req) {
        return client.queryRange(sql, req.getStart(), req.getEnd(), STEP, MetricLabels.class);
    }

    /** 灰度对比中经 waypoint 转发的集群内请求所用的 reporter。 */
    public static final String REPORTER_WAYPOINT = "waypoint";
    /** 灰度对比中网关流量使用的 reporter。 */
    public static final String REPORTER_GATEWAY = "source";

    /**
     * 按目标工作负载对比稳定版与灰度版的即时指标。同一 Service 转发到两个版本时仍能分别统计。
     * HTTP 返回请求速率、错误率和 P50、P99 延迟，TCP 返回新建连接速率和收发字节速率。
     * 请求速率缺失或为零时错误率为空，有请求但没有 5xx 序列时错误率为零。
     *
     * @param clusterId 目标集群标识
     * @param namespace 两个版本所在的命名空间
     * @param stableSvc 稳定版目标工作负载名称
     * @param canarySvc 灰度版目标工作负载名称
     * @param window 计算指标速率的时间窗口
     * @param tcp 是否查询 TCP 指标
     * @param reporter 区分集群内与网关流量的上报来源
     * @return 以 {@code stable} 和 {@code canary} 为键的两组指标
     * @throws CloudPlatformException 目标集群不存在或已删除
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

    /** 将同一目标工作负载的有效样本相加，忽略缺少工作负载标签的序列。 */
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

    /** 将集群标识转换为指标中的 {@code cluster_name} 标签值。 */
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
        s.setPoints(points);
        if (rows == null || rows.isEmpty() || rows.get(0).getValues() == null) {
            return s;
        }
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

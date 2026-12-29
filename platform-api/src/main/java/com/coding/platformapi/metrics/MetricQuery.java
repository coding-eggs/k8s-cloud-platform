package com.coding.platformapi.metrics;

import com.coding.platformapi.metrics.labels.DestinationWorkloadLabels;
import com.coding.platformapi.metrics.labels.DeviceLabels;
import com.coding.platformapi.metrics.labels.MeshEdgeLabels;
import com.coding.platformapi.metrics.labels.MeshErrorLabels;
import com.coding.platformapi.metrics.labels.MeshLatencyLabels;
import com.coding.platformapi.metrics.labels.MetricLabels;
import com.coding.platformapi.metrics.labels.NamespaceLabels;
import com.coding.platformapi.metrics.labels.WaypointPodLabels;

/**
 * 指标查询目录。每个常量包含 PromQL 模板及其返回序列的标签类型。
 * 无分组的汇总查询使用 {@link MetricLabels}，分组查询保留设备、命名空间或工作负载等标签。
 * 网络收发和磁盘读写各用独立的模板，调用方按资源范围填入查询参数。
 */
public enum MetricQuery {

    // Pod 详情按集群名、命名空间和 Pod 名精确匹配。
    /** 按 Pod 汇总最近 2 分钟的平均 CPU 用量，单位为核，排除名为 POD 的基础容器。 */
    POD_CPU_USED(MetricLabels.class,
        "sum(rate(container_cpu_usage_seconds_total{cluster_name=\"%s\",namespace=\"%s\",pod=\"%s\",container!=\"POD\", pod!=\"\"}[2m]))"),
    /** 按 Pod 汇总容器内存工作集，单位为字节，排除名为 POD 的基础容器。 */
    POD_MEMORY_USED(MetricLabels.class,
        "sum(container_memory_working_set_bytes{cluster_name=\"%s\",namespace=\"%s\",pod=\"%s\",container!=\"POD\", pod!=\"\"})"),
    // Pod 网络指标使用 interface 标识网卡，不能套用文件系统指标的 device 过滤条件。
    /** 指定 Pod 最近 2 分钟的网络接收速率，汇总各接口，单位为字节/秒。 */
    POD_NETWORK_RECEIVE(MetricLabels.class,
        "sum(rate(container_network_receive_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=\"%s\"}[2m]))"),

    /** 指定 Pod 最近 2 分钟的网络发送速率，汇总各接口，单位为字节/秒。 */
    POD_NETWORK_TRANSMIT(MetricLabels.class,
            "sum(rate(container_network_transmit_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=\"%s\"}[2m]))"),


    /** 指定 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘读取速率，按 2 分钟计算，单位为字节/秒。 */
    POD_DISK_READ(MetricLabels.class,
        "sum(rate(container_fs_reads_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=\"%s\",container!=\"POD\", device=~\"/dev/dm-.*\"}[2m]))"),

    /** 指定 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘写入速率，按 2 分钟计算，单位为字节/秒。 */
    POD_DISK_WRITE(MetricLabels.class,
            "sum(rate(container_fs_writes_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=\"%s\",container!=\"POD\", device=~\"/dev/dm-.*\"}[2m]))"),



    // 工作负载按集群名、命名空间、直接属主类型和属主名称正则关联 kube_pod_owner。
    // Deployment 的 Pod 由 ReplicaSet 直接管理，调用方先根据选择器查询 ReplicaSet，再按名称匹配。
    /** 按直接属主匹配 Pod，汇总最近 2 分钟的平均 CPU 用量，单位为核。 */
    WORKLOAD_CPU_USED(MetricLabels.class,
            "sum(rate(container_cpu_usage_seconds_total{cluster_name=\"%1$s\",namespace=\"%2$s\",container!=\"POD\",pod!=\"\"}[2m]) * on(namespace, pod) group_left(owner_kind, owner_name, owner_is_controller) kube_pod_owner{cluster_name=\"%1$s\",namespace=\"%2$s\",owner_kind=\"%3$s\",owner_name=~\"%4$s\"})"),
    /** 按直接属主匹配 Pod，汇总容器内存工作集，单位为字节。 */
    WORKLOAD_MEMORY_USED(MetricLabels.class,
            "sum(container_memory_working_set_bytes{cluster_name=\"%1$s\",namespace=\"%2$s\",container!=\"POD\",pod!=\"\"} * on(namespace, pod) group_left(owner_kind, owner_name, owner_is_controller) kube_pod_owner{cluster_name=\"%1$s\",namespace=\"%2$s\",owner_kind=\"%3$s\",owner_name=~\"%4$s\"})"),

    /** 对匹配属主的 Pod 汇总最近 2 分钟的网络接收速率，单位为字节/秒。 */
    WORKLOAD_NETWORK_RECEIVE(MetricLabels.class,
            "sum(rate(container_network_receive_bytes_total{cluster_name=\"%1$s\",namespace=\"%2$s\",container!=\"POD\",pod!=\"\"}[2m]) * on(namespace, pod) group_left(owner_kind, owner_name, owner_is_controller) kube_pod_owner{cluster_name=\"%1$s\",namespace=\"%2$s\",owner_kind=\"%3$s\",owner_name=~\"%4$s\"})"),
    /** 对匹配属主的 Pod 汇总最近 2 分钟的网络发送速率，单位为字节/秒。 */
    WORKLOAD_NETWORK_TRANSMIT(MetricLabels.class,
            "sum(rate(container_network_transmit_bytes_total{cluster_name=\"%1$s\",namespace=\"%2$s\",container!=\"POD\",pod!=\"\"}[2m]) * on(namespace, pod) group_left(owner_kind, owner_name, owner_is_controller) kube_pod_owner{cluster_name=\"%1$s\",namespace=\"%2$s\",owner_kind=\"%3$s\",owner_name=~\"%4$s\"})"),

    /** 对匹配属主的 Pod 汇总匹配 {@code /dev/dm-.*} 的设备的读取速率，按 2 分钟计算，单位为字节/秒。 */
    WORKLOAD_DISK_READ(MetricLabels.class,
            "sum(rate(container_fs_reads_bytes_total{cluster_name=\"%1$s\",namespace=\"%2$s\",container!=\"POD\", device=~\"/dev/dm-.*\",pod!=\"\"}[2m]) * on(namespace, pod) group_left(owner_kind, owner_name, owner_is_controller) kube_pod_owner{cluster_name=\"%1$s\",namespace=\"%2$s\",owner_kind=\"%3$s\",owner_name=~\"%4$s\"})"),
    /** 对匹配属主的 Pod 汇总匹配 {@code /dev/dm-.*} 的设备的写入速率，按 2 分钟计算，单位为字节/秒。 */
    WORKLOAD_DISK_WRITE(MetricLabels.class,
            "sum(rate(container_fs_writes_bytes_total{cluster_name=\"%1$s\",namespace=\"%2$s\",container!=\"POD\", device=~\"/dev/dm-.*\",pod!=\"\"}[2m]) * on(namespace, pod) group_left(owner_kind, owner_name, owner_is_controller) kube_pod_owner{cluster_name=\"%1$s\",namespace=\"%2$s\",owner_kind=\"%3$s\",owner_name=~\"%4$s\"})"),

    // 中间件实例可能包含多个工作负载，按集群名、命名空间和实例关联的 Pod 名称正则聚合。
    // 直接匹配 Pod 可以覆盖由 StrimziPodSet 等自定义资源管理的实例。
    /** 汇总该实例关联的 Pod 最近 2 分钟的平均 CPU 用量，单位为核。 */
    INSTANCE_CPU_USED(MetricLabels.class,
            "sum(rate(container_cpu_usage_seconds_total{cluster_name=\"%s\",namespace=\"%s\",pod=~\"%s\",container!=\"POD\"}[2m]))"),
    /** 按实例的 Pod 名称正则汇总容器内存工作集，单位为字节。 */
    INSTANCE_MEMORY_USED(MetricLabels.class,
            "sum(container_memory_working_set_bytes{cluster_name=\"%s\",namespace=\"%s\",pod=~\"%s\",container!=\"POD\"})"),
    /** 汇总实例下各 Pod 最近 2 分钟的网络接收速率，单位为字节/秒。 */
    INSTANCE_NETWORK_RECEIVE(MetricLabels.class,
            "sum(rate(container_network_receive_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=~\"%s\"}[2m]))"),
    /** 汇总实例下各 Pod 最近 2 分钟的网络发送速率，单位为字节/秒。 */
    INSTANCE_NETWORK_TRANSMIT(MetricLabels.class,
            "sum(rate(container_network_transmit_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=~\"%s\"}[2m]))"),
    /** 汇总实例下各 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘读取速率，按 2 分钟计算，单位为字节/秒。 */
    INSTANCE_DISK_READ(MetricLabels.class,
            "sum(rate(container_fs_reads_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=~\"%s\",container!=\"POD\",device=~\"/dev/dm-.*\"}[2m]))"),
    /** 汇总实例下各 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘写入速率，按 2 分钟计算，单位为字节/秒。 */
    INSTANCE_DISK_WRITE(MetricLabels.class,
            "sum(rate(container_fs_writes_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod=~\"%s\",container!=\"POD\",device=~\"/dev/dm-.*\"}[2m]))"),

    // 节点查询按 node_exporter 的 instance 标签选择目标，模板中多次出现的占位符均使用同一实例。
    /** 用 100% 减去各核最近 5 分钟的平均空闲比例，得到节点 CPU 使用率。 */
    NODE_CPU_USED(MetricLabels.class,
            "100 - (avg(rate(node_cpu_seconds_total{instance=\"%s\",mode=\"idle\"}[5m])) * 100)"),
    /** 节点内存总量减去可用内存 {@code MemAvailable}，单位为字节。 */
    NODE_MEMORY_USED(MetricLabels.class,
            "node_memory_MemTotal_bytes{instance=\"%s\"} - node_memory_MemAvailable_bytes{instance=\"%s\"}"),
    /** 节点 {@code Cached} 计数中的缓存内存，单位为字节。 */
    NODE_MEMORY_CACHED(MetricLabels.class,
            "node_memory_Cached_bytes{instance=\"%s\"}"),
    /** 节点 {@code Buffers} 计数中的缓冲区内存，单位为字节。 */
    NODE_MEMORY_BUFFERS(MetricLabels.class,
            "node_memory_Buffers_bytes{instance=\"%s\"}"),
    /** 节点完全空闲的内存 {@code MemFree}，与计算已用量时采用的可用内存口径不同，单位为字节。 */
    NODE_MEMORY_FREE(MetricLabels.class,
            "node_memory_MemFree_bytes{instance=\"%s\"}"),
    /** 节点列表使用的内存使用率，将总量与可用量之差除以总量，再换算为百分比。 */
    NODE_MEM_PERCENT(MetricLabels.class,
            "(node_memory_MemTotal_bytes{instance=\"%s\"} - node_memory_MemAvailable_bytes{instance=\"%s\"}) / node_memory_MemTotal_bytes{instance=\"%s\"} * 100"),
    /** 仅汇总设备名匹配 {@code ens.*} 的网卡最近 5 分钟的接收速率，单位为字节/秒。 */
    NODE_NETWORK_RECEIVE(MetricLabels.class,
            "sum(rate(node_network_receive_bytes_total{instance=\"%s\",device=~\"ens.*\"}[5m]))"),
    /** 仅汇总设备名匹配 {@code ens.*} 的网卡最近 5 分钟的发送速率，单位为字节/秒。 */
    NODE_NETWORK_TRANSMIT(MetricLabels.class,
            "sum(rate(node_network_transmit_bytes_total{instance=\"%s\",device=~\"ens.*\"}[5m]))"),
    /** 按设备分别计算最近 5 分钟的磁盘读取速率，排除 sr 和 loop 开头的设备，单位为字节/秒。 */
    NODE_DISK_READ(DeviceLabels.class,
            "sum by(device) (rate(node_disk_read_bytes_total{instance=\"%s\",device!~\"sr.*|loop.*\"}[5m]))"),
    /** 按设备分别计算最近 5 分钟的磁盘写入速率，排除 sr 和 loop 开头的设备，单位为字节/秒。 */
    NODE_DISK_WRITE(DeviceLabels.class,
            "sum by(device) (rate(node_disk_written_bytes_total{instance=\"%s\",device!~\"sr.*|loop.*\"}[5m]))"),

    // 命名空间汇总限定集群和空间，排除 Pod 名为空或容器名为 POD 的样本。
    /** 汇总目标命名空间内各 Pod 最近 2 分钟的平均 CPU 用量，单位为核。 */
    NAMESPACE_CPU_USED(MetricLabels.class,
            "sum(rate(container_cpu_usage_seconds_total{cluster_name=\"%s\",namespace=\"%s\",container!=\"POD\",pod!=\"\"}[2m]))"),
    /** 汇总目标命名空间内各 Pod 的容器内存工作集，单位为字节。 */
    NAMESPACE_MEMORY_USED(MetricLabels.class,
            "sum(container_memory_working_set_bytes{cluster_name=\"%s\",namespace=\"%s\",container!=\"POD\",pod!=\"\"})"),
    /** 汇总目标命名空间内各 Pod 最近 2 分钟的网络接收速率，单位为字节/秒。 */
    NAMESPACE_NETWORK_RECEIVE(MetricLabels.class,
            "sum(rate(container_network_receive_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod!=\"\",container!=\"POD\"}[2m]))"),
    /** 汇总目标命名空间内各 Pod 最近 2 分钟的网络发送速率，单位为字节/秒。 */
    NAMESPACE_NETWORK_TRANSMIT(MetricLabels.class,
            "sum(rate(container_network_transmit_bytes_total{cluster_name=\"%s\",namespace=\"%s\",pod!=\"\",container!=\"POD\"}[2m]))"),
    /** 汇总目标命名空间内各 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘读取速率，按 2 分钟计算，单位为字节/秒。 */
    NAMESPACE_DISK_READ(MetricLabels.class,
            "sum(rate(container_fs_reads_bytes_total{cluster_name=\"%s\",namespace=\"%s\",container!=\"POD\", device=~\"/dev/dm-.*\",pod!=\"\"}[2m]))"),
    /** 汇总目标命名空间内各 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘写入速率，按 2 分钟计算，单位为字节/秒。 */
    NAMESPACE_DISK_WRITE(MetricLabels.class,
            "sum(rate(container_fs_writes_bytes_total{cluster_name=\"%s\",namespace=\"%s\",container!=\"POD\", device=~\"/dev/dm-.*\",pod!=\"\"}[2m]))"),

    // 集群查询限定集群名，覆盖全部命名空间。按命名空间分组的结果还用于资源明细和租户汇总。
    /** 跨命名空间汇总集群中各 Pod 最近 2 分钟的平均 CPU 用量，单位为核。 */
    CLUSTER_CPU_USED(MetricLabels.class,
            "sum(rate(container_cpu_usage_seconds_total{cluster_name=\"%s\",container!=\"POD\",pod!=\"\"}[2m]))"),
    /** 跨命名空间汇总集群中各 Pod 的容器内存工作集，单位为字节。 */
    CLUSTER_MEMORY_USED(MetricLabels.class,
            "sum(container_memory_working_set_bytes{cluster_name=\"%s\",container!=\"POD\",pod!=\"\"})"),
    /** 按命名空间分别汇总最近 2 分钟的平均 CPU 用量，每条序列保留命名空间标签，单位为核。 */
    CLUSTER_CPU_USED_BY_NS(NamespaceLabels.class,
            "sum by (namespace)(rate(container_cpu_usage_seconds_total{cluster_name=\"%s\",container!=\"POD\",pod!=\"\"}[2m]))"),
    /** 按命名空间分别汇总容器内存工作集，每条序列保留命名空间标签，单位为字节。 */
    CLUSTER_MEMORY_USED_BY_NS(NamespaceLabels.class,
            "sum by (namespace)(container_memory_working_set_bytes{cluster_name=\"%s\",container!=\"POD\",pod!=\"\"})"),
    /** 跨命名空间汇总集群中各 Pod 最近 2 分钟的网络接收速率，单位为字节/秒。 */
    CLUSTER_NETWORK_RECEIVE(MetricLabels.class,
            "sum(rate(container_network_receive_bytes_total{cluster_name=\"%s\",container!=\"POD\", pod!=\"\"}[2m]))"),
    /** 跨命名空间汇总集群中各 Pod 最近 2 分钟的网络发送速率，单位为字节/秒。 */
    CLUSTER_NETWORK_TRANSMIT(MetricLabels.class,
            "sum(rate(container_network_transmit_bytes_total{cluster_name=\"%s\",container!=\"POD\", pod!=\"\"}[2m]))"),
    /** 跨命名空间汇总集群中各 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘读取速率，按 2 分钟计算，单位为字节/秒。 */
    CLUSTER_DISK_READ(MetricLabels.class,
            "sum(rate(container_fs_reads_bytes_total{cluster_name=\"%s\",container!=\"POD\",pod!=\"\",device=~\"/dev/dm-.*\"}[2m]))"),
    /** 跨命名空间汇总集群中各 Pod 在匹配 {@code /dev/dm-.*} 的设备上的磁盘写入速率，按 2 分钟计算，单位为字节/秒。 */
    CLUSTER_DISK_WRITE(MetricLabels.class,
            "sum(rate(container_fs_writes_bytes_total{cluster_name=\"%s\",container!=\"POD\",pod!=\"\",device=~\"/dev/dm-.*\"}[2m]))"),

    // 网格调用按源和目标的工作负载名称及命名空间分组，避免跨命名空间的同名工作负载合并。
    // Thanos 汇聚多个集群，所有查询均限制集群名。边查询另接收命名空间过滤片段和统计窗口。
    // 拓扑覆盖网关和 waypoint 上报的流量，不能将来源限定为 destination。
    /** 拓扑的边 + QPS（请求数/秒）。 */
    MESH_TOPOLOGY_EDGES(MeshEdgeLabels.class,
            "sum by (source_workload, destination_workload, source_workload_namespace, destination_workload_namespace) (rate(istio_requests_total{cluster_name=\"%s\"%s}[%s]))"),
    /** 同为边，但只看 5xx —— 与 EDGES 相除得错误率（分母是总量）。 */
    MESH_TOPOLOGY_ERRORS(MeshErrorLabels.class,
            "sum by (source_workload, destination_workload, source_workload_namespace, destination_workload_namespace) (rate(istio_requests_total{cluster_name=\"%s\",response_code=~\"5..\"%s}[%s]))"),
    /** 按有向边汇总请求耗时的直方图桶，再计算 P95 延迟，单位为毫秒。 */
    MESH_TOPOLOGY_LATENCY(MeshLatencyLabels.class,
            "histogram_quantile(0.95, sum by (le, source_workload, destination_workload, source_workload_namespace, destination_workload_namespace) (rate(istio_request_duration_milliseconds_bucket{cluster_name=\"%s\"%s}[%s])))"),
    /**
     * 按有向边汇总 TCP 发送速率，单位为字节/秒。长连接即使没有新建连接，也能体现传输量。
     * 已有同向 L7 调用时把速率附到该边上，其余连接单独生成 L4 边。
     */
    MESH_TOPOLOGY_L4_EDGES(MeshEdgeLabels.class,
            "sum by (source_workload, destination_workload, source_workload_namespace, destination_workload_namespace) (rate(istio_tcp_sent_bytes_total{cluster_name=\"%s\"%s}[%s]))"),
    /**
     * 平台视图按集群统计 {@code istio_build} 序列。租户查询由 {@link TenantMetricScope} 改写，
     * 只统计两端均在分配范围内的流量序列。即使当前计数为空，窗口内有可见边也视为租户采集可用。
     */
    MESH_TOPOLOGY_SCRAPED(MetricLabels.class,
            "count(istio_build{cluster_name=\"%s\"})"),
    /**
     * 按命名空间和 Pod 识别统计窗口内以 {@code reporter="waypoint"} 上报的代理。
     * 服务层从符合 Deployment 命名格式的 Pod 名还原工作负载名，标记代理节点及其 L4 中转边。
     */
    MESH_TOPOLOGY_WAYPOINTS(WaypointPodLabels.class,
            "count by (namespace, pod) (count_over_time({__name__=~\"istio_requests_total|istio_tcp_sent_bytes_total\",cluster_name=\"%s\",reporter=\"waypoint\"}[%s]))"),

    // 灰度查询依次填入集群名、命名空间、稳定版和灰度版的工作负载名称正则、统计窗口及 reporter。
    // 经 waypoint 路由时两个版本可能共用目标 Service，按 destination_workload 分组才能区分版本。
    /** 请求/秒 */
    CANARY_REQUESTS(DestinationWorkloadLabels.class,
            "sum by (destination_workload) (rate(istio_requests_total{cluster_name=\"%1$s\",destination_workload_namespace=\"%2$s\",destination_workload=~\"%3$s\",reporter=\"%5$s\"}[%4$s]))"),
    /** 5xx/秒，与 REQUESTS 相除得错误率 */
    CANARY_ERRORS(DestinationWorkloadLabels.class,
            "sum by (destination_workload) (rate(istio_requests_total{cluster_name=\"%1$s\",destination_workload_namespace=\"%2$s\",destination_workload=~\"%3$s\",reporter=\"%5$s\",response_code=~\"5..\"}[%4$s]))"),
    /** 按上报来源筛选请求，分别计算稳定版与灰度版目标工作负载在指定窗口内的中位延迟，单位为毫秒。 */
    CANARY_LATENCY_P50(DestinationWorkloadLabels.class,
            "histogram_quantile(0.5, sum by (le, destination_workload) (rate(istio_request_duration_milliseconds_bucket{cluster_name=\"%1$s\",destination_workload_namespace=\"%2$s\",destination_workload=~\"%3$s\",reporter=\"%5$s\"}[%4$s])))"),
    /** 按上报来源筛选请求，分别计算稳定版与灰度版目标工作负载在指定窗口内的 P99 延迟，单位为毫秒。 */
    CANARY_LATENCY_P99(DestinationWorkloadLabels.class,
            "histogram_quantile(0.99, sum by (le, destination_workload) (rate(istio_request_duration_milliseconds_bucket{cluster_name=\"%1$s\",destination_workload_namespace=\"%2$s\",destination_workload=~\"%3$s\",reporter=\"%5$s\"}[%4$s])))"),
    /** TCP：新建连接/秒 */
    CANARY_TCP_CONNECTIONS(DestinationWorkloadLabels.class,
            "sum by (destination_workload) (rate(istio_tcp_connections_opened_total{cluster_name=\"%1$s\",destination_workload_namespace=\"%2$s\",destination_workload=~\"%3$s\",reporter=\"%5$s\"}[%4$s]))"),
    /** TCP：收发字节/秒 */
    CANARY_TCP_BYTES(DestinationWorkloadLabels.class,
            "sum by (destination_workload) (rate(istio_tcp_sent_bytes_total{cluster_name=\"%1$s\",destination_workload_namespace=\"%2$s\",destination_workload=~\"%3$s\",reporter=\"%5$s\"}[%4$s])) + sum by (destination_workload) (rate(istio_tcp_received_bytes_total{cluster_name=\"%1$s\",destination_workload_namespace=\"%2$s\",destination_workload=~\"%3$s\",reporter=\"%5$s\"}[%4$s]))"),

    ;

    private final Class<?> labelType;
    private final String sql;

    MetricQuery(Class<?> labelType, String sql) {
        this.labelType = labelType;
        this.sql = sql;
    }

    public Class<?> labelType() {
        return labelType;
    }

    public String sql() {
        return sql;
    }
}

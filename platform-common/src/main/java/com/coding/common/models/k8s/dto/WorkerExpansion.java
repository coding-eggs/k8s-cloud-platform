package com.coding.common.models.k8s.dto;

import java.util.List;

/** 工作节点扩容登记、状态及集群实际观测值。 */
public final class WorkerExpansion {
    private WorkerExpansion() {}
    /**
     * 参与工作节点扩容的主机信息。
     *
     * @param name 主机名称
     * @param ip 主机 IP 地址
     * @param sshUser SSH 用户名
     * @param sshPort SSH 端口
     */
    public record Host(String name, String ip, String sshUser, int sshPort) {}
    /**
     * 新建扩容任务的请求。
     *
     * @param clusterId 集群标识
     * @param workers 工作节点列表
     */
    public record Request(String clusterId, List<Host> workers) {}
    /**
     * 定位已有扩容任务的参数。
     *
     * @param clusterId 集群标识
     * @param jobId 任务标识
     */
    public record Target(String clusterId, String jobId) {}
    /**
     * 工作节点扩容进度。
     *
     * @param jobId 任务标识
     * @param clusterId 集群标识
     * @param clusterUid 集群 UID
     * @param startedAt 开始时间
     * @param checkedAt 检查时间
     * @param error 错误信息
     * @param host 目标主机
     * @param phase 任务阶段
     * @param nodeUid 节点 UID
     */
    public record Status(String jobId, String clusterId, String clusterUid, long startedAt,
                         long checkedAt, String error, Host host, String phase, String nodeUid) {}
    /**
     * 单个节点的实际观测值。
     *
     * @param name 节点名称
     * @param uid 节点 UID
     * @param internalIps 节点内网地址
     * @param createdAt 创建时间
     * @param ready 节点是否就绪
     */
    public record Observed(String name, String uid, List<String> internalIps, long createdAt, boolean ready) {}
    /**
     * 用于复核扩容进度的集群观测结果。
     *
     * @param clusterUid 集群 UID
     * @param nodes 观测到的节点
     */
    public record Observation(String clusterUid, List<Observed> nodes) {}
}

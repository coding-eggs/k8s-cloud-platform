package com.coding.common.models.k8s.dto;

import java.util.List;

/** 工作节点扩容登记、状态及集群实际观测值。 */
public final class WorkerExpansion {
    private WorkerExpansion() {}
    /** 参与工作节点扩容的主机信息。 */
    public record Host(String name, String ip, String sshUser, int sshPort) {}
    /** 新建扩容任务的请求。 */
    public record Request(String clusterId, List<Host> workers) {}
    /** 定位已有扩容任务的参数。 */
    public record Target(String clusterId, String jobId) {}
    /** 工作节点扩容进度。 */
    public record Status(String jobId, String clusterId, String clusterUid, long startedAt,
                         long checkedAt, String error, Host host, String phase, String nodeUid) {}
    /** 单个节点的实际观测值。 */
    public record Observed(String name, String uid, List<String> internalIps, long createdAt, boolean ready) {}
    /** 用于复核扩容进度的集群观测结果。 */
    public record Observation(String clusterUid, List<Observed> nodes) {}
}

package com.coding.common.models.k8s.dto;

import java.util.List;

/** 工作节点扩容登记、状态及集群实际观测值。 */
public final class WorkerExpansion {
    private WorkerExpansion() {}
    public record Host(String name, String ip, String sshUser, int sshPort) {}
    public record Request(String clusterId, List<Host> workers) {}
    public record Target(String clusterId, String jobId) {}
    public record Status(String jobId, String clusterId, String clusterUid, long startedAt,
                         long checkedAt, String error, Host host, String phase, String nodeUid) {}
    public record Observed(String name, String uid, List<String> internalIps, long createdAt, boolean ready) {}
    public record Observation(String clusterUid, List<Observed> nodes) {}
}

package com.coding.data.models.system;

import lombok.Data;

/** 一条预期节点记录及其任务的集群/基线信息。 */
@Data
public class WorkerRegistration {
    private String jobId;
    private String clusterId;
    private String clusterUid;
    private String baselineUids;
    private long startedAt;
    private long deadline;
    private long checkedAt;
    private String error;
    private String name;
    private String ip;
    private String sshUser;
    private int sshPort;
    private String phase;
    private String nodeUid;
}

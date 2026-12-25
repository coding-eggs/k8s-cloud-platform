package com.coding.data.models.k8s;

import lombok.Data;

/** 保存命名空间分配对应的快照计划。 */
@Data
public class SnapshotPlan {
    private String id;
    private String allocationId;
    private String tenantId;
    private String clusterId;
    private String namespace;
    private String ownerName;
    private boolean platformScope;
    private String pvcName;
    private String pvcUid;
    private String className;
    private String localTime;
    private String zoneId;
    private int retainCount;
    private String channel;
    private boolean paused;
    private long nextAt;
    private long skipBefore;
}

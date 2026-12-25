package com.coding.data.models.k8s;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

/** 保存快照任务单次运行的状态和结果。 */
@Data
public class SnapshotRun {
    private String id;
    private String kind;
    private String state;
    private String allocationId;
    private String namespaceUid;
    private String ownerName;
    private boolean platformScope;
    private String planId;
    private String snapshotName;
    private String snapshotUid;
    @JsonIgnore
    private String ownerToken;
    private String storageClassName;
    private String accessMode;
    private String size;
    private String pvcUid;
    private String podUid;
    private String snapshotCursor;
    private String pvcCursor;
    private String podCursor;
    private long dueAt;
    private long startedAt;
    private Long finishedAt;
    private String message;
    private boolean cleanupPending;
    private boolean retired;
    private String noticeState;
    private String noticeError;
}

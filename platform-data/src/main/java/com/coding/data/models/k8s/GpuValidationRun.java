package com.coding.data.models.k8s;

import lombok.Data;

/** Durable attempt. A scheduled job's identity is committed before contacting Kubernetes. */
@Data
public class GpuValidationRun {
    private String id;
    private String clusterId;
    private String groupKey;
    private int attempt;
    private String status;
    private long createdAt;
    private Long finishedAt;
    private String representative;
    private String jobUid;
    private String requestJson;
    private String groupJson;
    private String evidenceJson;
    private String logText;
    private String message;
    private boolean cleanupPending;
    private String recoveryMessage;
    private int raceRetries;
}

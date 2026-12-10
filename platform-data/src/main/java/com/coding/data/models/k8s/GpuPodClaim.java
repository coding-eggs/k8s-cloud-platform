package com.coding.data.models.k8s;

import java.sql.Timestamp;
import lombok.Data;

@Data
public class GpuPodClaim {
    private String clusterId;
    private String namespaceName;
    private String podUid;
    private String requestUid;
    private String podName;
    private String amountsJson;
    private Timestamp reservedAt;
    private boolean observed;
}

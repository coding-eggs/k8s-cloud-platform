package com.coding.data.models.k8s;

import lombok.Data;

@Data
public class GpuQuotaPolicy {
    private String clusterId;
    private String namespaceName;
    private String namespaceUid;
    private long revision;
    private String desiredJson;
    private String status;
    private String message;
}

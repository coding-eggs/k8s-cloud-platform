package com.coding.data.models.k8s;

import lombok.Data;

@Data
public class GpuQuotaScope {
    private String clusterId;
    private String namespaceName;
    private String namespaceUid;
    private String rulesJson;
}

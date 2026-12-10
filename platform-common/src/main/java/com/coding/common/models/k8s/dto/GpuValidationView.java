package com.coding.common.models.k8s.dto;

import lombok.Data;
import java.util.List;
import java.util.Map;

@Data
public class GpuValidationView {
    private String groupKey, pool, specId, product, architecture, officialStatus, officialSource, scope;
    private List<String> nodes;
    private Map<String,String> baseline;
    private String status, id, representative, deviceUuid, image, driverVersion, toolkitVersion, pluginVersion,
            operatorVersion, jobName, jobUid, actualProduct, computation, finishedAt, message;
    private Integer attempt;
    public record Query(String clusterId, String groupKey, String id) {}
}

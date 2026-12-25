package com.coding.common.models.k8s.dto;

import lombok.Data;
import java.util.List;
import java.util.Map;

/** 按设备组展示 GPU 规格、架构和验收状态。 */
@Data
public class GpuValidationView {
    private String groupKey, pool, specId, product, architecture, officialStatus, officialSource, scope;
    private List<String> nodes;
    private Map<String,String> baseline;
    private String status, id, representative, deviceUuid, image, driverVersion, toolkitVersion, pluginVersion,
            operatorVersion, jobName, jobUid, actualProduct, computation, finishedAt, message;
    private Integer attempt;
    /**
     * 验收结果的查询条件。
     *
     * @param clusterId 集群标识
     * @param groupKey 验收分组键
     * @param id 验收记录标识
     */
    public record Query(String clusterId, String groupKey, String id) {}
}

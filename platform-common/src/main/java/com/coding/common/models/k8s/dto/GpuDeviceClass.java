package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/** 按集群盘点。规格名由 ResourceSlice 推导，客户端不能指定选择器或提交 YAML。 */
public final class GpuDeviceClass {
    private GpuDeviceClass() {}

    public record Query(String clusterId, String specId) {}
    public record Inventory(List<NodeDTO> nodes, Map<String, Summary> classes) {}
    public record Summary(String state, boolean quotasKnown, List<Quota> quotas) {}
    public record Quota(String namespace, String name, boolean managed, Long hard, Long used) {}
    public record Detail(String specId, String state, String expression, String actualYaml, String expectedYaml) {}
}

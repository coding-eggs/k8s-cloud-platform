package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/** 按集群盘点。规格名由 ResourceSlice 推导，客户端不能指定选择器或提交 YAML。 */
public final class GpuDeviceClass {
    private GpuDeviceClass() {}

    public record Query(String clusterId, String specId) {}
    public record Inventory(List<NodeDTO> nodes, Map<String, Summary> classes, boolean classesKnown) {
        public Inventory(List<NodeDTO> nodes, Map<String, Summary> classes) { this(nodes, classes, true); }
    }
    public record Summary(String state, boolean quotasKnown, List<Quota> quotas, String product, Long nominalGb) {
        public Summary(String state, boolean quotasKnown, List<Quota> quotas) { this(state, quotasKnown, quotas, null, null); }
    }
    public record Dependency(String kind, String namespace, String name, String node, String reason) {}
    public record Check(String uid, String resourceVersion, List<Dependency> dependencies, List<String> errors) {
        public boolean allowed() { return errors.isEmpty() && dependencies.isEmpty(); }
    }
    public record Delete(String clusterId, String specId, String uid, String resourceVersion) {}
    public record Quota(String namespace, String name, boolean managed, Long hard, Long used) {}
    public record Detail(String specId, String state, String expression, String actualYaml, String expectedYaml) {}
}

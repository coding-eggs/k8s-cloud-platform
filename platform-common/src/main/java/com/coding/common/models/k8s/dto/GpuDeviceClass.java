package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/** 按集群盘点。规格名由 ResourceSlice 推导，客户端不能指定选择器或提交 YAML。 */
public final class GpuDeviceClass {
    private GpuDeviceClass() {}

    /** 查询设备类的定位条件。 */
    public record Query(String clusterId, String specId) {}
    /** 集群设备类清单。 */
    public record Inventory(List<NodeDTO> nodes, Map<String, Summary> classes, boolean classesKnown) {
        public Inventory(List<NodeDTO> nodes, Map<String, Summary> classes) { this(nodes, classes, true); }
    }
    /** 设备类摘要。 */
    public record Summary(String state, boolean quotasKnown, List<Quota> quotas, String product, Long nominalGb) {
        public Summary(String state, boolean quotasKnown, List<Quota> quotas) { this(state, quotasKnown, quotas, null, null); }
    }
    /** 清理设备类前需检查的关联对象。 */
    public record Dependency(String kind, String namespace, String name, String node, String reason) {}
    /** 设备类清理检查结果。 */
    public record Check(String uid, String resourceVersion, List<Dependency> dependencies, List<String> errors) {
        public boolean allowed() { return errors.isEmpty() && dependencies.isEmpty(); }
    }
    /** 设备类删除请求。 */
    public record Delete(String clusterId, String specId, String uid, String resourceVersion) {}
    /** 设备类关联的配额信息。 */
    public record Quota(String namespace, String name, boolean managed, Long hard, Long used) {}
    /** 单个设备类及其关联信息。 */
    public record Detail(String specId, String state, String expression, String actualYaml, String expectedYaml) {}
}

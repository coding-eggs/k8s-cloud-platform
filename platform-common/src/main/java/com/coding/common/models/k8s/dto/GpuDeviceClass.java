package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/** 按集群盘点。规格名由 ResourceSlice 推导，客户端不能指定选择器或提交 YAML。 */
public final class GpuDeviceClass {
    private GpuDeviceClass() {}

    /**
     * 查询设备类的定位条件。
     *
     * @param clusterId 集群标识
     * @param specId GPU 规格标识
     */
    public record Query(String clusterId, String specId) {}
    /**
     * 集群设备类清单。
     *
     * @param nodes 节点清单
     * @param classes 设备类清单
     * @param classesKnown 是否已获取设备类信息
     */
    public record Inventory(List<NodeDTO> nodes, Map<String, Summary> classes, boolean classesKnown) {
        public Inventory(List<NodeDTO> nodes, Map<String, Summary> classes) { this(nodes, classes, true); }
    }
    /**
     * 设备类摘要。
     *
     * @param state 设备类状态
     * @param quotasKnown 是否已获取配额信息
     * @param quotas 关联配额
     * @param product GPU 型号
     * @param nominalGb 标称显存容量（GB）
     */
    public record Summary(String state, boolean quotasKnown, List<Quota> quotas, String product, Long nominalGb) {
        public Summary(String state, boolean quotasKnown, List<Quota> quotas) { this(state, quotasKnown, quotas, null, null); }
    }
    /**
     * 清理设备类前需检查的关联对象。
     *
     * @param kind 依赖资源类型
     * @param namespace 命名空间名称
     * @param name 依赖资源名称
     * @param node 所在节点
     * @param reason 依赖原因
     */
    public record Dependency(String kind, String namespace, String name, String node, String reason) {}
    /**
     * 设备类清理检查结果。
     *
     * @param uid 设备类 UID
     * @param resourceVersion 资源版本号
     * @param dependencies 依赖检查结果
     * @param errors 检查错误列表
     */
    public record Check(String uid, String resourceVersion, List<Dependency> dependencies, List<String> errors) {
        public boolean allowed() { return errors.isEmpty() && dependencies.isEmpty(); }
    }
    /**
     * 设备类删除请求。
     *
     * @param clusterId 集群标识
     * @param specId GPU 规格标识
     * @param uid 待删除设备类的 UID
     * @param resourceVersion 资源版本号
     */
    public record Delete(String clusterId, String specId, String uid, String resourceVersion) {}
    /**
     * 设备类关联的配额信息。
     *
     * @param namespace 命名空间名称
     * @param name 配额名称
     * @param managed 是否由平台管理
     * @param hard 配额上限
     * @param used 已用配额
     */
    public record Quota(String namespace, String name, boolean managed, Long hard, Long used) {}
    /**
     * 单个设备类及其关联信息。
     *
     * @param specId GPU 规格标识
     * @param state 设备类状态
     * @param expression 设备选择表达式
     * @param actualYaml 实际配置的 YAML
     * @param expectedYaml 期望配置的 YAML
     */
    public record Detail(String specId, String state, String expression, String actualYaml, String expectedYaml) {}
}

package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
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
    @Schema(name = "GpuDeviceClassQuery", description = "按集群和 GPU 规格查询设备类的条件")
    public record Query(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "GPU 规格标识") String specId) {}
    /**
     * 集群设备类清单。
     *
     * @param nodes 节点清单
     * @param classes 设备类清单
     * @param classesKnown 是否已获取设备类信息
     */
    @Schema(description = "集群节点与 GPU 设备类清单")
    public record Inventory(
            @Schema(description = "节点清单") List<NodeDTO> nodes,
            @Schema(description = "设备类清单") Map<String, Summary> classes,
            @Schema(description = "是否已获取设备类信息") boolean classesKnown) {
        /**
         * 将设备类信息标记为已获取，即使清单为空也按已知结果处理。
         *
         * @param nodes 本次盘点的节点
         * @param classes 按 GPU 规格标识索引的设备类摘要
         */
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
    @Schema(description = "GPU 设备类的状态、型号与配额摘要")
    public record Summary(
            @Schema(description = "设备类状态") String state,
            @Schema(description = "是否已获取配额信息") boolean quotasKnown,
            @Schema(description = "关联配额") List<Quota> quotas,
            @Schema(description = "GPU 型号") String product,
            @Schema(description = "标称显存容量（GB）") Long nominalGb) {
        /**
         * 仅记录设备类状态和配额引用，将 GPU 型号和标称显存留空。
         *
         * @param state 当前规格的设备类状态
         * @param quotasKnown 是否已获取配额信息，用于区分查询结果未知和没有引用
         * @param quotas 引用该设备类的配额
         */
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
    @Schema(name = "GpuDeviceClassDependency", description = "清理 GPU 设备类前需要核查的依赖资源")
    public record Dependency(
            @Schema(description = "依赖资源类型") String kind,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "依赖资源名称") String name,
            @Schema(description = "所在节点") String node,
            @Schema(description = "依赖原因") String reason) {}
    /**
     * 设备类清理检查结果。
     *
     * @param uid 设备类 UID
     * @param resourceVersion 资源版本号
     * @param dependencies 依赖检查结果
     * @param errors 检查错误列表
     */
    @Schema(description = "GPU 设备类删除前的依赖检查结果")
    public record Check(
            @Schema(description = "设备类 UID") String uid,
            @Schema(description = "资源版本号") String resourceVersion,
            @Schema(description = "依赖检查结果") List<Dependency> dependencies,
            @Schema(description = "检查错误列表") List<String> errors) {
        /**
         * 判断设备类是否通过删除前的依赖检查。
         *
         * @return 仅当检查无错误且没有依赖资源时返回 {@code true}
         */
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
    @Schema(description = "按 GPU 规格与资源身份删除设备类的请求")
    public record Delete(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "GPU 规格标识") String specId,
            @Schema(description = "待删除设备类的 UID") String uid,
            @Schema(description = "资源版本号") String resourceVersion) {}
    /**
     * 设备类关联的配额信息。
     *
     * @param namespace 命名空间名称
     * @param name 配额名称
     * @param managed 是否由平台管理
     * @param hard 配额上限
     * @param used 已用配额
     */
    @Schema(name = "GpuDeviceClassQuota", description = "GPU 设备类关联的配额上限与已用量")
    public record Quota(
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "配额名称") String name,
            @Schema(description = "是否由平台管理") boolean managed,
            @Schema(description = "配额上限") Long hard,
            @Schema(description = "已用配额") Long used) {}
    /**
     * 单个设备类及其关联信息。
     *
     * @param specId GPU 规格标识
     * @param state 设备类状态
     * @param expression 设备选择表达式
     * @param actualYaml 实际配置的 YAML
     * @param expectedYaml 期望配置的 YAML
     */
    @Schema(name = "GpuDeviceClassDetail", description = "GPU 设备类的选择条件、实际配置与期望配置")
    public record Detail(
            @Schema(description = "GPU 规格标识") String specId,
            @Schema(description = "设备类状态") String state,
            @Schema(description = "设备选择表达式") String expression,
            @Schema(description = "实际配置的 YAML") String actualYaml,
            @Schema(description = "期望配置的 YAML") String expectedYaml) {}
}

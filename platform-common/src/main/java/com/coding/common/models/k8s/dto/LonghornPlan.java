package com.coding.common.models.k8s.dto;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Longhorn V1。所有选中节点使用相同的独立挂载点，绝不从请求接收任意 Helm values。
 *
 * @param nodes 计划使用的节点
 * @param diskPath 磁盘目录
 * @param replicas 副本数
 * @param reservedPercentage 预留空间百分比
 */
public record LonghornPlan(List<String> nodes, String diskPath, int replicas, int reservedPercentage) {
    public static final String RELEASE = "platform-longhorn";
    public static final String NS = "longhorn-system";
    public static final String VERSION = "1.12.2";
    public static final String LABEL = "platform.coding/longhorn";
    public static final String PROBE_IMAGE = "docker.io/library/busybox:1.37.0";

    /**
     * 安装预检的目标和配置。
     *
     * @param clusterId 集群标识
     * @param plan 安装计划
     * @param imageSource 镜像来源
     */
    public record Query(String clusterId, LonghornPlan plan, String imageSource) {}
    /**
     * 节点探测所需的信息。
     *
     * @param clusterId 集群标识
     * @param plan 待探测的安装计划
     * @param host 镜像仓库主机地址
     * @param project 仓库项目
     */
    public record Probe(String clusterId, LonghornPlan plan, String host, String project) {}
    /**
     * 预检中的单项结果。
     *
     * @param node 探测节点
     * @param passed 是否通过探测
     * @param message 探测结果说明
     */
    public record Result(String node, boolean passed, String message) {}
    /**
     * 汇总存储安装前的检查结果。
     *
     * @param results 各节点探测结果
     */
    public record Report(List<Result> results) {}

    /** 校验存储安装计划中的节点和磁盘配置。 */
    public void validate() {
        if (nodes == null || nodes.isEmpty() || nodes.size() > 100 || new HashSet<>(nodes).size() != nodes.size()
                || nodes.stream().anyMatch(n -> n == null || n.length() > 253 || !n.matches("[a-z0-9]([a-z0-9.-]*[a-z0-9])?"))) {
            reject("请选择 1 到 100 个不同的 Longhorn 节点");
        }
        if (replicas < 1 || replicas > 3 || replicas > nodes.size()) {
            reject("副本数须为 1 到 3，且不能超过所选节点数");
        }
        if (diskPath == null || diskPath.length() > 200
                || !diskPath.matches("/(mnt|data|srv)(/[a-zA-Z0-9][a-zA-Z0-9._-]*)+")) {
            reject("请填写 /mnt、/data 或 /srv 下的独立磁盘挂载点，例如 /mnt/longhorn");
        }
        if (reservedPercentage < 0 || reservedPercentage > 90) {
            reject("磁盘预留比例须为 0% 到 90%");
        }
    }

    /** 核对存储计划与目标环境的兼容性。 */
    public void requireCompatible(LonghornPlan previous) {
        if (previous != null && (!nodes.containsAll(previous.nodes()) || !diskPath.equals(previous.diskPath())
                || replicas != previous.replicas() || reservedPercentage != previous.reservedPercentage())) {
            reject("升级只能增加节点。已有磁盘、预留比例和存储类副本数不能原地变更");
        }
    }

    public static void reject(String reason) {
        throw new CloudPlatformException(EnumResponseType.ERROR, reason);
    }

    /** 生成安装存储组件所需的配置。 */
    public Map<String, Object> values() {
        validate();
        return Map.of("global", Map.of("nodeSelector", Map.of(LABEL, "true")),
                "persistence", Map.of("defaultClass", false, "defaultClassReplicaCount", replicas,
                        "reclaimPolicy", "Retain", "defaultFsType", "ext4"),
                "defaultSettings", Map.ofEntries(
                        Map.entry("systemManagedComponentsNodeSelector", LABEL + ":true"),
                        Map.entry("createDefaultDiskLabeledNodes", true), Map.entry("defaultDataPath", diskPath),
                        Map.entry("storageReservedPercentageForDefaultDisk", reservedPercentage),
                        Map.entry("storageOverProvisioningPercentage", 100), Map.entry("storageMinimalAvailablePercentage", 25),
                        Map.entry("defaultReplicaCount", replicas), Map.entry("replicaSoftAntiAffinity", false),
                        Map.entry("allowVolumeCreationWithDegradedAvailability", false),
                        Map.entry("v1DataEngine", true), Map.entry("v2DataEngine", false),
                        Map.entry("upgradeChecker", false), Map.entry("deletingConfirmationFlag", false)));
    }
}

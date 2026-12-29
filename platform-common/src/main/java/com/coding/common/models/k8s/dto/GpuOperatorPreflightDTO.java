package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Cluster observations from the GPU Operator install preflight. Null counts mean node listing failed. */
@Schema(description = "GPU Operator 安装前的集群检查结果")
@Data
public class GpuOperatorPreflightDTO {
    /** Ownership values are ABSENT, PLATFORM, EXTERNAL or UNKNOWN. */
    @Schema(description = "Operator 归属，取值为 ABSENT、PLATFORM、EXTERNAL 或 UNKNOWN")
    private String operatorOwnership = "UNKNOWN";
    @Schema(description = "Kubernetes 版本")
    private String kubernetesVersion;
    @Schema(description = "DRA 是否可用")
    private boolean draAvailable;
    /** Null or a missing node means that the feature metric was not observed. */
    @Schema(description = "API Server 的 DRA 扩展资源功能观测结果，空值表示未观测到指标")
    private Boolean apiServerDraExtendedResource;
    @Schema(description = "各节点 kubelet 的 DRA 扩展资源支持情况")
    private Map<String, Boolean> kubeletDraExtendedResource = new LinkedHashMap<>();
    /** PASSED, DENIED, UNKNOWN, or PENDING when the namespace does not exist yet. */
    @Schema(description = "特权 Pod 检查结果，命名空间尚未创建时可为 PENDING")
    private String privilegedPodCheck = "UNKNOWN";
    @Schema(description = "是否存在分配冲突")
    private boolean allocationConflict;
    @Schema(description = "Helm 发布归属")
    private String releaseOwnership = "UNKNOWN";
    @Schema(description = "控制器检查结果")
    private List<Controller> controllers = new ArrayList<>();
    @Schema(description = "节点特征发现组件归属")
    private String nfdOwnership = "UNKNOWN";
    @Schema(description = "是否存在随附的 NFD 组件")
    private Boolean bundledNfdPresent = false;
    @Schema(description = "NFD 工作负载")
    private List<String> nfdWorkloads = new ArrayList<>();
    @Schema(description = "插件状态")
    private String pluginState = "UNKNOWN";
    @Schema(description = "独立部署的插件列表")
    private List<String> standalonePlugins = new ArrayList<>();
    @Schema(description = "已发现 GPU 的节点数")
    private Integer discoveredGpuNodes;
    @Schema(description = "已上报 GPU 的节点数")
    private Integer reportedGpuNodes;
    /** Ready、未暂停调度且至少有一张可分配整卡。这里不扣除已申请的卡。 */
    @Schema(description = "Ready、未暂停调度且至少有一张可分配整卡")
    private Integer availableGpuNodes;
    @Schema(description = "节点检查结果")
    private List<NodeEvidence> nodes = new ArrayList<>();
    /** Namespace enforce label, ABSENT, UNLABELED or UNKNOWN. */
    @Schema(description = "命名空间的安全策略 enforce 标签或观测状态")
    private String namespacePolicy = "UNKNOWN";
    /** Representative Helm, controller, CRD and RBAC permissions only. */
    @Schema(description = "Helm、控制器、CRD 和 RBAC 的代表性权限检查结果")
    private String prerequisitesAccess = "UNKNOWN";
    @Schema(description = "缺少的权限")
    private List<String> missingPermissions = new ArrayList<>();
    @Schema(description = "无法确定的资源作用域")
    private List<String> unknownScopes = new ArrayList<>();

    /** 安装预检观察到的控制器信息。 */
    @Schema(description = "GPU 安装预检中的控制器状态与归属")
    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Controller {
        @Schema(description = "命名空间名称")
        private String namespace;
        @Schema(description = "控制器名称")
        private String name;
        @Schema(description = "镜像引用")
        private String image;
        @Schema(description = "控制器版本")
        private String version;
        @Schema(description = "是否就绪")
        private Boolean ready;
        @Schema(description = "就绪副本数")
        private Integer readyReplicas;
        @Schema(description = "期望副本数")
        private Integer desiredReplicas;
        @Schema(description = "控制器归属")
        private String ownership;
    }

    /** 单个节点的 GPU 识别证据。 */
    @Schema(description = "单个节点的 GPU 识别信息与驱动状态")
    @Data @NoArgsConstructor @AllArgsConstructor
    public static class NodeEvidence {
        @Schema(description = "节点名称")
        private String name;
        @Schema(description = "操作系统")
        private String os;
        @Schema(description = "操作系统镜像")
        private String osImage;
        @Schema(description = "内核版本")
        private String kernelVersion;
        @Schema(description = "容器运行时")
        private String runtime;
        @Schema(description = "GPU 发现情况")
        private String discovery;
        @Schema(description = "GPU 型号")
        private String product;
        @Schema(description = "GPU 资源键")
        private List<String> resourceKeys;
        @Schema(description = "驱动归属信息")
        private NodeGpuDTO.Owner driver;
        @Schema(description = "工具包归属信息")
        private NodeGpuDTO.Owner toolkit;
        @Schema(description = "跳过驱动安装的标记")
        private Boolean skipDriver;
        /** Version of the ready DRA driver running on this node. */
        @Schema(description = "节点上已就绪的 DRA 驱动版本")
        private String pluginVersion;
        @Schema(description = "插件镜像标识")
        private String pluginImageId;
        /** WSL discovery label can attract Operator operands before the DRA driver reports a GPU. */
        @Schema(description = "是否发现 WSL 的 GPU 提示标签")
        private Boolean wslGpuHint;
        /** Independent of discovery: ResourceSlices can outlive the node heartbeat. */
        @Schema(description = "节点可用性，与 GPU 发现状态分开判断")
        private String availability;

        /**
         * 根据节点上报的容器运行时版本推断 CDI 支持情况，此只读字段不接受请求中的赋值。
         *
         * @return 版本对应的 CDI 支持状态，无法判定时返回 {@code UNKNOWN}
         */
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        @Schema(description = "根据容器运行时判断的 CDI 支持情况")
        public GpuOperatorPolicy.CdiSupport getCdiSupport() {
            return GpuOperatorPolicy.cdiSupport(runtime);
        }
    }
}

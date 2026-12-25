package com.coding.common.models.k8s.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Cluster observations from the GPU Operator install preflight. Null counts mean node listing failed. */
@Data
public class GpuOperatorPreflightDTO {
    /** Ownership values are ABSENT, PLATFORM, EXTERNAL or UNKNOWN. */
    private String operatorOwnership = "UNKNOWN";
    private String kubernetesVersion;
    private boolean draAvailable;
    /** Null or a missing node means that the feature metric was not observed. */
    private Boolean apiServerDraExtendedResource;
    private Map<String, Boolean> kubeletDraExtendedResource = new LinkedHashMap<>();
    /** PASSED, DENIED, UNKNOWN, or PENDING when the namespace does not exist yet. */
    private String privilegedPodCheck = "UNKNOWN";
    private boolean allocationConflict;
    private String releaseOwnership = "UNKNOWN";
    private List<Controller> controllers = new ArrayList<>();
    private String nfdOwnership = "UNKNOWN";
    private Boolean bundledNfdPresent = false;
    private List<String> nfdWorkloads = new ArrayList<>();
    private String pluginState = "UNKNOWN";
    private List<String> standalonePlugins = new ArrayList<>();
    private Integer discoveredGpuNodes;
    private Integer reportedGpuNodes;
    /** Ready、未暂停调度且至少有一张可分配整卡。这里不扣除已申请的卡。 */
    private Integer availableGpuNodes;
    private List<NodeEvidence> nodes = new ArrayList<>();
    /** Namespace enforce label, ABSENT, UNLABELED or UNKNOWN. */
    private String namespacePolicy = "UNKNOWN";
    /** Representative Helm, controller, CRD and RBAC permissions only. */
    private String prerequisitesAccess = "UNKNOWN";
    private List<String> missingPermissions = new ArrayList<>();
    private List<String> unknownScopes = new ArrayList<>();

    /** 安装预检观察到的控制器信息。 */
    @Data @NoArgsConstructor @AllArgsConstructor
    public static class Controller {
        private String namespace;
        private String name;
        private String image;
        private String version;
        private Boolean ready;
        private Integer readyReplicas;
        private Integer desiredReplicas;
        private String ownership;
    }

    /** 单个节点的 GPU 识别证据。 */
    @Data @NoArgsConstructor @AllArgsConstructor
    public static class NodeEvidence {
        private String name;
        private String os;
        private String osImage;
        private String kernelVersion;
        private String runtime;
        private String discovery;
        private String product;
        private List<String> resourceKeys;
        private NodeGpuDTO.Owner driver;
        private NodeGpuDTO.Owner toolkit;
        private Boolean skipDriver;
        /** Version of the ready DRA driver running on this node. */
        private String pluginVersion;
        private String pluginImageId;
        /** WSL discovery label can attract Operator operands before the DRA driver reports a GPU. */
        private Boolean wslGpuHint;
        /** Independent of discovery: ResourceSlices can outlive the node heartbeat. */
        private String availability;

        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        public GpuOperatorPolicy.CdiSupport getCdiSupport() {
            return GpuOperatorPolicy.cdiSupport(runtime);
        }
    }
}

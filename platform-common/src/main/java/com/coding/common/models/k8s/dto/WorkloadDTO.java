package com.coding.common.models.k8s.dto;

import com.coding.common.models.k8s.BaseResources;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;
import java.util.Map;

/**
 * 工作负载统一 DTO（Deployment / StatefulSet / DaemonSet 共用基础表单字段）。
 * kind ∈ deployment | statefulset | daemonset（继承自 BaseResources，create/update 按它分发）。
 */
@Schema(description = "工作负载的通用配置与运行状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class WorkloadDTO extends BaseResources {
    @Schema(description = "工作负载 UID")
    private String uid;

    /** 期望副本数（DaemonSet 无此概念，为 null） */
    @Schema(description = "期望副本数（DaemonSet 无此概念，为 null）")
    private Integer replicas;

    /** 详情只读诊断，实际扩容始终重新校验集群中的模板。 */
    @Schema(description = "详情只读诊断，实际扩容始终重新校验集群中的模板", accessMode = Schema.AccessMode.READ_ONLY)
    private String scaleUpBlockedReason;
    /** 更新时仅修改 spec.replicas。 */
    @Schema(description = "更新时仅修改 spec.replicas")
    private Boolean replicasOnly;

    /** 就绪副本数（仅查询返回） */
    @Schema(description = "就绪副本数（仅查询返回）")
    private Integer readyReplicas;

    /** Deployment 状态中实际处于终止过程的副本数量。 */
    @Schema(description = "Deployment 状态中实际处于终止过程的副本数量")
    private Integer terminatingReplicas;

    /** 状态原因（未完全就绪时的说明，来自 workload.status.conditions；正常时为空） */
    @Schema(description = "状态原因")
    private String statusReason;

    /** 容器镜像列表（基础表单取全部容器 image） */
    @Schema(description = "容器镜像列表（基础表单取全部容器 image）")
    private List<String> images;

    /** ：绑定到本工作负载的 Service 及其端口。写路径忽略 */
    @Schema(description = "绑定到本工作负载的 Service 及其端口，写入时忽略")
    private List<ExposedService> exposedServices;

    /** 容器端口（创建时可选，仅查询不返回） */
    @Schema(description = "容器端口（创建时可选，仅查询不返回）")
    private List<PortDTO> ports;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /** 描述 → metadata.annotations["description"] */
    @Schema(description = "描述")
    private String description;

    /** STS 专属 headless service 名，默认 = name */
    @Schema(description = "serviceName（StatefulSet 专属）")
    private String serviceName;

    /** 新建 Pod 就绪且无容器崩溃后被视为可用的最短秒数（deployment + statefulset；默认 0） */
    @Schema(description = "minReadySeconds（Deployment/StatefulSet，默认 0）")
    private Integer minReadySeconds;

    /** Deployment 专属：是否暂停更新 */
    @Schema(description = "paused（Deployment 专属）")
    private Boolean paused;

    /** StatefulSet 专属 Pod 管理策略：OrderedReady / Parallel */
    @Schema(description = "podManagementPolicy（StatefulSet 专属，OrderedReady/Parallel）")
    private String podManagementPolicy;

    /** StatefulSet 专属 PVC 保留策略 */
    @Schema(description = "persistentVolumeClaimRetentionPolicy（StatefulSet 专属）")
    private PersistentVolumeClaimRetentionPolicyDTO persistentVolumeClaimRetentionPolicy;

    /** StatefulSet 专属编号起始值 */
    @Schema(description = "ordinals（StatefulSet 专属）")
    private OrdinalsDTO ordinals;

    /** 更新策略（kind 感知） */
    @Schema(description = "更新策略")
    private StrategyDTO strategy;

    /** STS 专属卷声明模板 */
    @Schema(description = "volumeClaimTemplates（StatefulSet 专属）")
    private List<PvcTemplateDTO> volumeClaimTemplates;

    /** Pod 选择器 = spec.selector.matchLabels（仅查询返回；用于反查该工作负载的 Pod，勿硬编码 app=） */
    @Schema(description = "Pod 选择器 matchLabels")
    private Map<String, String> selector;

    /** 完整 PodSpec（三种 kind 共享）★核心 */
    @Schema(description = "Pod 模板（完整 PodSpec）")
    private PodTemplateDTO podTemplate;

    /** 对外暴露的 Service：名称 + 类型 + 端口（port:nodePort）。仅 list/get 返回 */
    @Schema(description = "对外暴露工作负载的 Service 信息")
    @Data
    public static class ExposedService {
        /** Service 名称 */
        @Schema(description = "Service 名称")
        private String name;
        /** NodePort / LoadBalancer / ClusterIP / ExternalName */
        @Schema(description = "类型（NodePort / LoadBalancer / ClusterIP / ExternalName）")
        private String type;

        @Schema(description = "服务暴露的端口列表")
        private List<ExposedPort> ports;
    }

    /** 暴露端口：Service 端口 + 节点端口 */
    @Schema(description = "工作负载关联的服务端口与节点端口")
    @Data
    public static class ExposedPort {
        @Schema(description = "服务端口")
        private Integer port;
        @Schema(description = "节点端口")
        private Integer nodePort;
    }

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/workloads";
    }

}

package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;
import java.util.Map;

/**
 * Service DTO（基础表单字段）
 */
@Schema(description = "Kubernetes Service 网络与端口配置")
@Data
@EqualsAndHashCode(callSuper = true)
public class ServiceDTO extends BaseResources {

    /** ClusterIP / NodePort / LoadBalancer / ExternalName，缺省 ClusterIP */
    @Schema(description = "ClusterIP / NodePort / LoadBalancer / ExternalName，缺省 ClusterIP")
    private String type = "ClusterIP";

    @Schema(description = "服务端口列表")
    private List<ServicePortDTO> ports;

    /** Pod 选择器（label map）：绑定工作负载/Pod 时由后端解析填充；留空=端点由外部管理。仅非 ExternalName */
    @Schema(description = "Pod 选择器（label map）：绑定工作负载/Pod 时由后端解析填充；留空=端点由外部管理")
    private Map<String, String> selector;

    /** 集群 IP：创建可指定（空=自动分配 / "None"=headless / 具体 IP）；编辑时 K8s 禁改。仅查询亦返回 */
    @Schema(description = "集群 IP：创建可指定（空=自动分配 / \"None\"=headless / 具体 IP）；编辑时 K8s 禁改")
    private String clusterIp;

    // ---- 网络 / IP（除 ExternalName 外适用）----
    /** 集群 IP 列表（双栈最多 2 个，须与 ipFamilies 对应；[0] 必须等于 clusterIp）。仅查询/创建 */
    @Schema(description = "集群 IP 列表（双栈最多 2 个，须与 ipFamilies 对应；[0] 必须等于 clusterIp）")
    private List<String> clusterIps;
    /** 节点额外接受的 IP（K8s 不管理） */
    @Schema(description = "节点额外接受的 IP（K8s 不管理）")
    private List<String> externalIps;
    /** IP 族列表（IPv4 / IPv6，双栈最多 2 个） */
    @Schema(description = "IP 族列表（IPv4 / IPv6，双栈最多 2 个）")
    private List<String> ipFamilies;
    /** 单/双栈策略：SingleStack / PreferDualStack / RequireDualStack，缺省 SingleStack */
    @Schema(description = "单/双栈策略：SingleStack / PreferDualStack / RequireDualStack，缺省 SingleStack")
    private String ipFamilyPolicy;

    // ---- 流量策略 ----
    /** 内部（ClusterIP）流量策略：Cluster / Local */
    @Schema(description = "内部（ClusterIP）流量策略：Cluster / Local")
    private String internalTrafficPolicy;
    /** 外部（NodePort/ExternalIPs/LB）流量策略：Cluster / Local */
    @Schema(description = "外部（NodePort/ExternalIPs/LB）流量策略：Cluster / Local")
    private String externalTrafficPolicy;
    /** 会话保持：None / ClientIP，缺省 None */
    @Schema(description = "会话保持：None / ClientIP，缺省 None")
    private String sessionAffinity;
    /** ClientIP 会话保持秒数（1–86400，默认 10800）；仅 sessionAffinity=ClientIP 生效。对应 spec.sessionAffinityConfig.clientIP.timeoutSeconds */
    @Schema(description = "ClientIP 会话保持秒数（1–86400，默认 10800）；仅 sessionAffinity=ClientIP 生效")
    private Integer sessionAffinityTimeoutSeconds;
    /** 忽略 ready/not-ready，未就绪 Pod 也纳入端点（StatefulSet headless 对等发现常用） */
    @Schema(description = "忽略 ready/not-ready，未就绪 Pod 也纳入端点（StatefulSet headless 对等发现常用）")
    private Boolean publishNotReadyAddresses;

    // ---- LoadBalancer 专属 ----
    /** LB 是否自动分配 NodePort，缺省 true；仅 type=LoadBalancer */
    @Schema(description = "LB 是否自动分配 NodePort，缺省 true；仅 type=LoadBalancer")
    private Boolean allocateLoadBalancerNodePorts;
    /** LB 健康检查 nodePort；仅 type=LoadBalancer 且 externalTrafficPolicy=Local；一旦设置不可改 */
    @Schema(description = "LB 健康检查 nodePort；仅 type=LoadBalancer 且 externalTrafficPolicy=Local；一旦设置不可改")
    private Integer healthCheckNodePort;
    /** LB 实现类别（label 风格标识）；仅 LoadBalancer；一旦设置不可改 */
    @Schema(description = "LB 实现类别（label 风格标识）；仅 LoadBalancer；一旦设置不可改")
    private String loadBalancerClass;
    /** 限制经云 LB 的源 IP / CIDR */
    @Schema(description = "限制经云 LB 的源 IP / CIDR")
    private List<String> loadBalancerSourceRanges;

    // ---- ExternalName 专属 ----
    /** 外部别名（CNAME，小写 RFC-1123）；仅 type=ExternalName */
    @Schema(description = "外部别名（CNAME，小写 RFC-1123）；仅 type=ExternalName")
    private String externalName;

    /** selector 绑定来源（平台侧）：type=workload|pod + name。后端据此解析 selector；非 K8s 字段，转发 k8s-server 前剥离、不落库 */
    @Schema(description = "selector 绑定来源（平台侧）：type=workload|pod + name")
    private SelectorRef selectorRef;

    /** 按资源类型和名称引用服务选择目标。 */
    @Schema(description = "服务选择器绑定的目标资源引用")
    @Data
    public static class SelectorRef {
        /** workload / pod */
        @Schema(description = "类型（workload / pod）")
        private String type;
        /** 工作负载名 / Pod 名 */
        @Schema(description = "工作负载名 / Pod 名")
        private String name;
    }

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/services";
    }

}

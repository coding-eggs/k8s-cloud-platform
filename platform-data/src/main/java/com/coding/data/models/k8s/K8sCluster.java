package com.coding.data.models.k8s;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.sql.Date;
import java.util.Map;

import lombok.Data;

/**
 * K8s集群信息表
 * k8s_cluster
 */
@Schema(description = "Kubernetes 集群基础信息与连接配置")
@Data
public class K8sCluster {
    /**
     * 集群id
     */
    @Schema(description = "集群id")
    private String clusterId;

    /**
     * 集群名称
     */
    @Schema(description = "集群名称")
    private String clusterName;

    /**
     * .kube/config 文件
     */
    @Schema(description = ".kube/config 文件")
    private String kubeconfig;

    @Schema(description = "集群连接配置修订版本")
    private long connectionRevision;

    /**
     * 集群版本
     */
    @Schema(description = "集群版本")
    private String version;

    /**
     * istio version
     */
    @Schema(description = "Istio 版本")
    private String istioVersion;

    /**
     * calico version
     */
    @Schema(description = "Calico 版本")
    private String calicoVersion;

    /**
     * 容器运行时
     */
    @Schema(description = "容器运行时")
    private String containerRuntime;

    /** 手工登记与实测独立存储。仅向管理员返回解析后的快照。 */
    @JsonIgnore
    private String probedVersionsJson;
    @Schema(description = "探测到的版本信息")
    private Map<String, Observation> probedVersions;
    /**
     * 单次集群观测值及采样时间。
     *
     * @param value 观测值
     * @param sampledAt 采样时间
     */
    @Schema(description = "集群单次观测的结果与采样时间")
    public record Observation(
            @Schema(description = "观测值") String value,
            @Schema(description = "采样时间") long sampledAt) {}

    /**
     * Prometheus 地址（仅记录，本监控功能不用）
     */
    @Schema(description = "Prometheus 地址（仅记录，本监控功能不用）")
    private String prometheusUrl;

    /**
     * Grafana 地址（仅记录）
     */
    @Schema(description = "Grafana 地址（仅记录）")
    private String grafanaUrl;

    /**
     * 平台访问该集群对象存储（S3）的地址，例如 http://192.168.31.80:38333。
     *
     * <p>空 = 按组件安装位置推导集群内地址（见 {@code ComponentRecipeCatalog}）。
     * 只有平台够不到该集群的 ClusterIP 时（平台在集群外、或业务集群）才需要填。
     */
    @Schema(description = "平台访问该集群对象存储的 S3 服务地址")
    private String objectStorageUrl;

    /**
     * 镜像仓库地址（{@code host[:端口]}，不带 scheme）：空 = 用平台默认
     * （{@code platform.image-registry.host}）或 Harbor 组件的安装记录。
     */
    @Schema(description = "镜像仓库地址（host[:端口]，不带 scheme）：空 = 用平台默认 （platform.image-registry.host）或 Harbor 组件的安装记录")
    private String imageRegistryHost;

    /** 镜像仓库项目（默认 platform）：空 = 用平台默认 */
    @Schema(description = "镜像仓库项目（默认 platform）：空 = 用平台默认")
    private String imageRegistryProject;

    /**
     * 集群描述
     */
    @Schema(description = "集群描述")
    private String description;

    /**
     * IP栈类型：IPV4/IPV6/IPV4_AND_IPV6
     */
    @Schema(description = "IP栈类型：IPV4/IPV6/IPV4_AND_IPV6")
    private IPStack ipStack;

    /**
     * 状态：CONNECTED/DISCONNECTED/CONNECTING/ERROR
     */
    @Schema(description = "状态：CONNECTED/DISCONNECTED/CONNECTING/ERROR")
    private ClusterStatus status;

    /**
     * 是否开启, 0 关闭，1 开启
     */
    @Schema(description = "是否开启, 0 关闭，1 开启")
    private Integer enabled;

    /**
     * 最后一次心跳时间
     */
    @Schema(description = "最后一次心跳时间")
    private Date lastHeartbeatTime;

    /**
     * 创建时间
     */
    @Schema(description = "创建时间")
    private Date createdAt;

    /**
     * 更新时间
     */
    @Schema(description = "更新时间")
    private Date updatedAt;

    /**
     * 软删除时间，NULL = 未删除
     */
    @Schema(description = "软删除时间，NULL = 未删除")
    private Date deletedAt;

    /**
     * 集群 API 能力（JSON：group → versions[]），运行时 discovery 探测后持久化
     */
    @Schema(description = "集群 API 能力（JSON：group → versions[]），运行时 discovery 探测后持久化")
    private String capability;

    /**
     * 集群画像：MANAGEMENT=平台自身所在集群（多装 Thanos 等底座）；BUSINESS=业务集群（默认）。
     * 见 docs/development/cluster-prerequisites.md §6
     */
    @Schema(description = "集群画像：MANAGEMENT=平台自身所在集群（多装 Thanos 等底座）；BUSINESS=业务集群（默认）")
    private String clusterRole;

    /** 集群支持的 IP 协议栈。 */
    public enum IPStack {
        IPV4, IPV6 ,IPV4_AND_IPV6
    }

    /** 集群连接状态。 */
    public enum ClusterStatus {
        CONNECTED,          // 正常连接
        DISCONNECTED,       // 连接失败
        CONNECTING,         // 正在连接中
        ERROR               // 其他错误
    }
}

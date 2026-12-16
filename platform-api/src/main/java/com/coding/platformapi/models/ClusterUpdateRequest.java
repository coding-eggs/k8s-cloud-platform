package com.coding.platformapi.models;

import com.coding.data.models.k8s.K8sCluster;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "集群更新请求")
public class ClusterUpdateRequest {

    @Schema(description = "集群id", requiredMode = Schema.RequiredMode.REQUIRED)
    private String clusterId;

    @Schema(description = "集群名称")
    private String clusterName;

    @Schema(description = "集群描述")
    private String description;

    @Schema(description = "kubeconfig 明文（留空 = 保留原值；填写 = 重新探测 + 重新加密）")
    private String kubeconfig;

    @Schema(description = "集群版本", example = "v1.29.0")
    private String version;

    @Schema(description = "Istio 版本", example = "1.21.0")
    private String istioVersion;

    @Schema(description = "Calico 版本", example = "3.27.0")
    private String calicoVersion;

    @Schema(description = "容器运行时", example = "containerd")
    private String containerRuntime;

    @Schema(description = "IP栈类型：IPV4/IPV6/IPV4_AND_IPV6", example = "IPV4")
    private K8sCluster.IPStack ipStack;

    @Schema(description = "Prometheus 地址（仅记录，本监控功能不用）")
    private String prometheusUrl;

    @Schema(description = "Grafana 地址（仅记录）")
    private String grafanaUrl;

    @Schema(description = "平台访问该集群对象存储(S3)的地址；留空 = 按组件安装位置推导集群内地址",
            example = "http://192.168.31.80:38333")
    private String objectStorageUrl;

    @Schema(description = "集群画像：MANAGEMENT(平台自身所在集群) / BUSINESS(业务集群，默认)",
            example = "BUSINESS")
    private String clusterRole;

    @Schema(description = "允许租户配置控制面调度，未传时保留原值。开启后租户负载可能与控制面共用节点和出口 IP。")
    private Boolean allowTenantControlPlaneScheduling;

    @Schema(description = "镜像仓库地址 host[:端口]（不带 scheme）；空串 = 清空（回退到 Harbor 安装记录/平台默认）")
    private String imageRegistryHost;

    @Schema(description = "镜像仓库项目（默认 platform）；空串 = 清空")
    private String imageRegistryProject;
}

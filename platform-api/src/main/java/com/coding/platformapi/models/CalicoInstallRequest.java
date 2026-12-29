package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Calico 的网络参数（安装/升级时在表单里填）。
 *
 * <p>⚠️ 与集群现有网络不一致会**直接断网**：CIDR 必须是该集群的 Pod CIDR，
 * 封装方式必须与集群网络方案一致。
 */
@Schema(description = "Calico 安装或升级时的网络配置")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CalicoInstallRequest {
    /** Pod CIDR（如 192.168.0.0/16） */
    @Schema(description = "Pod CIDR（如 192.168.0.0/16）")
    private String podCidr;
    /** 封装方式：IPIP / VXLAN / IPIPCrossSubnet / VXLANCrossSubnet / None */
    @Schema(description = "封装方式：IPIP / VXLAN / IPIPCrossSubnet / VXLANCrossSubnet / None")
    private String encapsulation;
    /** 本次明确选择的 HostEndpoint 自动创建开关。未传时新安装采用组件默认值，升级保留实况。 */
    @Schema(description = "本次明确选择的 HostEndpoint 自动创建开关")
    private Boolean hostEndpointAutoCreate;
    /** 编辑或升级时从集群读取的 KubeControllersConfiguration/default 版本。 */
    @Schema(description = "编辑或升级时从集群读取的 KubeControllersConfiguration/default 版本")
    private String hostEndpointResourceVersion;

    /**
     * 仅指定 Pod 网络参数，不提交主机端点自动创建开关或资源版本。新装沿用默认值，升级保留集群现状。
     *
     * @param podCidr 目标集群的 Pod 地址段
     * @param encapsulation 与集群网络方案一致的封装模式
     */
    public CalicoInstallRequest(String podCidr, String encapsulation) {
        this(podCidr, encapsulation, null, null);
    }
}

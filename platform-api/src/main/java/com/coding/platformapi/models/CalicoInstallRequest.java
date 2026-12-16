package com.coding.platformapi.models;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Calico 的网络参数（安装/升级时在表单里填）。
 *
 * <p>⚠️ 与集群现有网络不一致会**直接断网**：CIDR 必须是该集群的 Pod CIDR，
 * 封装方式必须与集群网络方案一致。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class CalicoInstallRequest {
    /** Pod CIDR（如 192.168.0.0/16） */
    private String podCidr;
    /** 封装方式：IPIP / VXLAN / IPIPCrossSubnet / VXLANCrossSubnet / None */
    private String encapsulation;
    /** 本次明确选择的 HostEndpoint 自动创建开关。未传时新安装采用组件默认值，升级保留实况。 */
    private Boolean hostEndpointAutoCreate;
    /** 编辑或升级时从集群读取的 KubeControllersConfiguration/default 版本。 */
    private String hostEndpointResourceVersion;

    public CalicoInstallRequest(String podCidr, String encapsulation) {
        this(podCidr, encapsulation, null, null);
    }
}

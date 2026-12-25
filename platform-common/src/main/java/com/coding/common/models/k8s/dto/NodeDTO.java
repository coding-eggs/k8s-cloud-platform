package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * 节点 DTO（集群级，无命名空间）。labels 继承自 {@link BaseResources}（供标签编辑整体回写）。
 * 容量/可分配量为基础单位 BigDecimal（CPU=核数、内存=字节），前端负责展示格式化与汇总。
 */
@Schema(description = "集群节点的基础信息、资源容量与运行状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class NodeDTO extends BaseResources {

    /** Ready 条件状态：True=Ready / False=NotReady / Unknown */
    @Schema(description = "Ready 条件状态：True=Ready / False=NotReady / Unknown")
    private String status;
    @Schema(description = "GPU 观测信息")
    private NodeGpuDTO gpu;
    /** 仅在单节点详情中返回当前代次的设备切片。 */
    @Schema(description = "仅在单节点详情中返回当前代次的设备切片")
    private DraView.Slices resourceSlices;
    /** Resource names alone allow cluster-wide verification of dedicated quota keys. */
    @Schema(description = "节点上的扩展资源名称集合")
    private Set<String> extendedResourceKeys;
    /** spec.unschedulable（cordon 状态） */
    @Schema(description = "spec.unschedulable（cordon 状态）")
    private Boolean unschedulable;
    /** node-role.kubernetes.io/* 的 key 后缀（control-plane/worker/...） */
    @Schema(description = "node-role.kubernetes.io/* 的 key 后缀（control-plane/worker/...）")
    private List<String> roles;
    @Schema(description = "kubelet 版本")
    private String kubeletVersion;
    @Schema(description = "操作系统")
    private String os;
    @Schema(description = "处理器架构")
    private String arch;
    @Schema(description = "内核版本")
    private String kernelVersion;
    @Schema(description = "容器运行时版本")
    private String containerRuntimeVersion;
    @Schema(description = "操作系统镜像")
    private String osImage;
    @Schema(description = "Pod 地址段")
    private String podCidr;
    @Schema(description = "节点内网地址")
    private String internalIp;
    @Schema(description = "节点外网地址")
    private String externalIp;
    @Schema(description = "节点 CPU 总容量（核）")
    private BigDecimal cpuCapacity;
    @Schema(description = "节点内存总容量（字节）")
    private BigDecimal memoryCapacity;
    @Schema(description = "节点可分配 CPU 量（核）")
    private BigDecimal cpuAllocatable;
    @Schema(description = "节点可分配内存量（字节）")
    private BigDecimal memoryAllocatable;
    /** allocatable.pods（最大可调度 Pod 数） */
    @Schema(description = "allocatable.pods（最大可调度 Pod 数）")
    private Long podsLimit;
    /** 节点上 Pod 数（运行时统计，仅查询返回） */
    @Schema(description = "节点上 Pod 数（运行时统计，仅查询返回）")
    private Long podCount;
    /** 节点上所有 Pod 的 CPU requests 合计（毫核，运行时统计，仅查询返回） */
    @Schema(description = "节点上所有 Pod 的 CPU requests 合计（毫核，运行时统计，仅查询返回）")
    private Long cpuRequestMillicores;
    /** 节点上所有 Pod 的内存 requests 合计（字节，运行时统计，仅查询返回） */
    @Schema(description = "节点上所有 Pod 的内存 requests 合计（字节，运行时统计，仅查询返回）")
    private Long memRequestBytes;
    @Schema(description = "节点状态条件")
    private List<NodeConditionDTO> conditions;
    @Schema(description = "节点污点")
    private List<NodeTaintDTO> taints;
    /** ISO-8601 创建时间 */
    @Schema(description = "ISO-8601 创建时间")
    private String creationTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/nodes";
    }
}

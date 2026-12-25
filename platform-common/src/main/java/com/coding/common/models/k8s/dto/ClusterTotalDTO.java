package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 集群资源总量（{@link ClusterAggregateDTO#getTotal()}，「Σ 出来的那一行」）。
 * <p>口径：cpu=核、memory=字节，均为基础单位 {@link BigDecimal}（前端负责格式化）。
 * <p>allocated 三态中的 <b>allocated</b> 就是这里的 {@code cpuRequest/memRequest}（K8s 实际调度口径 = requests）。
 * 另记 limits（超卖观测用）。{@code namespaceCount} = 本次聚合里出现过的命名空间数
 * （有平台可见对象的命名空间；不含"空空如也"的 ns，与 per-ns 明细表行数一致）。
 */
@Schema(description = "集群内各类资源的总量统计")
@Data
public class ClusterTotalDTO {

    /** Σ pod.spec.containers[].resources.requests.cpu（核） */
    @Schema(description = "Σ pod.spec.containers[].resources.requests.cpu（核）")
    private BigDecimal cpuRequest;
    /** Σ pod.spec.containers[].resources.requests.memory（字节） */
    @Schema(description = "Σ pod.spec.containers[].resources.requests.memory（字节）")
    private BigDecimal memRequest;
    /** Σ pod.spec.containers[].resources.limits.cpu（核） */
    @Schema(description = "Σ pod.spec.containers[].resources.limits.cpu（核）")
    private BigDecimal cpuLimit;
    /** Σ pod.spec.containers[].resources.limits.memory（字节） */
    @Schema(description = "Σ pod.spec.containers[].resources.limits.memory（字节）")
    private BigDecimal memLimit;

    @Schema(description = "Pod 数量")
    private int podCount;
    /** 非异常且 phase=Running 的 Pod 数 */
    @Schema(description = "非异常且 phase=Running 的 Pod 数")
    private int podRunning;
    /** 异常原因恰为「Pending」的 Pod 数（单纯等调度 / 建容器；拉镜像失败等更严重的原因归异常） */
    @Schema(description = "异常原因恰为「Pending」的 Pod 数（单纯等调度 / 建容器；拉镜像失败等更严重的原因归异常）")
    private int podPending;
    /** 非异常且 phase=Succeeded（Job 跑完）的 Pod 数。异常数 = podCount - 三者之和 */
    @Schema(description = "非异常且 phase=Succeeded（Job 跑完）的 Pod 数")
    private int podSucceeded;
    @Schema(description = "Deployment 数量")
    private int deploymentCount;
    @Schema(description = "StatefulSet 数量")
    private int statefulsetCount;
    @Schema(description = "DaemonSet 数量")
    private int daemonsetCount;
    @Schema(description = "Service 数量")
    private int serviceCount;
    /** 出现过的命名空间数（pods/workloads/services/PVC/quota 任一有对象） */
    @Schema(description = "出现过的命名空间数（pods/workloads/services/PVC/quota 任一有对象）")
    private int namespaceCount;
    @Schema(description = "持久卷声明数量")
    private int pvcCount;
    @Schema(description = "持久卷数量")
    private int pvCount;
}

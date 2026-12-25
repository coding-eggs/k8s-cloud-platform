package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;
import java.util.Set;
import lombok.Data;

/** 按节点聚合的 Pod 统计（列表页「实际 Pod 数 + 请求分配率」用）。 */
@Schema(description = "按节点汇总的 Pod 状态与资源使用统计")
@Data
public class NodePodStatDTO {
    @Schema(description = "节点名称")
    private String nodeName;
    /** Effective bound, non-terminal Pod requests by extended resource name. */
    @Schema(description = "按扩展资源名汇总已绑定且未终止的 Pod 的有效请求量")
    private Map<String, Long> deviceRequests;
    /** Ready Operator operands on this node, keyed by driver / toolkit. */
    @Schema(description = "节点上已就绪的 Operator 组件，按驱动和工具包区分")
    private Map<String, String> gpuOperands;
    @Schema(description = "使用设备的容器")
    private Map<String, Set<String>> deviceContainers;
    /** 该节点上实际运行的 Pod 数 */
    @Schema(description = "该节点上实际运行的 Pod 数")
    private long podCount;
    /** sum(pod.cpu.requests)，毫核 */
    @Schema(description = "sum(pod.cpu.requests)，毫核")
    private long cpuRequestMillicores;
    /** sum(pod.memory.requests)，字节 */
    @Schema(description = "sum(pod.memory.requests)，字节")
    private long memRequestBytes;

    @Schema(description = "CPU 限制总量（毫核）")
    private long cpuLimitMillicores;

    @Schema(description = "内存限制总量（字节）")
    private long memLimitBytes;

    /** Pod 状态分桶，口径同集群聚合（NamespaceStatDTO.podRunning 等）；podAbnormal = 其余全部 */
    @Schema(description = "Pod 状态分桶，口径同集群聚合（NamespaceStatDTO.podRunning 等）；podAbnormal = 其余全部")
    private long podRunning;

    @Schema(description = "等待中的 Pod 数量")
    private long podPending;

    @Schema(description = "成功结束的 Pod 数量")
    private long podSucceeded;

    @Schema(description = "异常 Pod 数量")
    private long podAbnormal;
}

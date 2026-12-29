package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 一条工作负载探测结果。{@code error} 非空 = 探测失败（消费方据此判 UNKNOWN，不能说成"未安装"）。
 */
@Schema(description = "单个工作负载的探测结果")
@Data
public class WorkloadProbeResultDTO {
    /** 供执行面和平台共用的公开提示，避免把集群响应带入组件状态。 */
    public static final String READ_FAILED = "工作负载读取失败，请检查集群连接和访问权限";
    public static final String CONNECTION_REFUSED = "工作负载读取失败，连接被拒";

    @Schema(description = "是否找到目标工作负载")
    private boolean found;
    @Schema(description = "命名空间名称")
    private String namespace;
    @Schema(description = "工作负载类型")
    private String kind;
    /** 命中的工作负载名 */
    @Schema(description = "命中的工作负载名")
    private String name;
    /** app.kubernetes.io/version 标签优先，否则 image tag 原文（已剥 digest）；都没有 → null */
    @Schema(description = "app.kubernetes.io/version 标签优先，否则 image tag 原文（已剥 digest）；都没有 → null")
    private String version;
    @Schema(description = "已就绪副本数")
    private Integer ready;
    @Schema(description = "期望副本数")
    private Integer desired;
    /** 人读的一句话："3/3 就绪" / "命中 2 个（a, b），取第一个" */
    @Schema(description = "人读的一句话：\"3/3 就绪\" / \"命中 2 个（a, b），取第一个\"")
    private String detail;
    /** 非空 = 这次探测失败（集群不可达 / 无权限），与 found=false 是两件事 */
    @Schema(description = "非空 = 这次探测失败（集群不可达 / 无权限），与 found=false 是两件事")
    private String error;
}

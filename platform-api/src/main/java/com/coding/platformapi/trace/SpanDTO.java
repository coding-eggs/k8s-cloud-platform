package com.coding.platformapi.trace;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/** 归一化后的 span（从 Tempo 的 OTLP JSON 拍平）。 */
@Schema(description = "调用链中的单个追踪跨度")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SpanDTO {
    @Schema(description = "跨度标识")
    private String spanId;
    @Schema(description = "父跨度标识")
    private String parentSpanId;
    @Schema(description = "操作名称")
    private String name;
    /** resource.service.name */
    @Schema(description = "跨度所属的服务名称")
    private String serviceName;
    /** resource.cluster.name（gateway 统一 upsert） */
    @Schema(description = "resource.cluster.name（gateway 统一 upsert）")
    private String clusterName;
    @Schema(description = "命名空间名称")
    private String namespace;
    @JsonIgnore
    private String allocationId;
    @Schema(description = "开始时间戳（纳秒）")
    private String startTimeUnixNano;
    @Schema(description = "结束时间戳（纳秒）")
    private String endTimeUnixNano;
    @Schema(description = "耗时（毫秒）")
    private Long durationMs;
    @Schema(description = "跨度状态码")
    private String statusCode;
    @Schema(description = "跨度属性")
    private Map<String, String> attributes;
}

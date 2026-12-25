package com.coding.platformapi.trace;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** 一条 trace 的全部 span（按开始时间升序）。 */
@Schema(description = "调用链详情及其跨度列表")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TraceDetailDTO {
    @Schema(description = "链路追踪标识")
    private String traceId;
    @Schema(description = "链路中的跨度列表")
    private List<SpanDTO> spans;
}

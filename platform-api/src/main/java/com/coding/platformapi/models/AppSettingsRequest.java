package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** 应用设置的入参：链路追踪 / 服务网格，见 AppSettings */
@Schema(description = "应用的链路追踪与服务网格设置")
@Data
public class AppSettingsRequest {

    @Schema(description = "应用标识")
    private String appId;

    @Schema(description = "租户标识")
    private String tenantId;

    /** {tracing, sampling, mesh:{mode: none|l4|l7, waypoint}}；null / 空 = 全部跟随 */
    @Schema(description = "{tracing, sampling, mesh:{mode: none|l4|l7, waypoint}}；null / 空 = 全部跟随")
    private Map<String, Object> settings;

    /** 读到的 settingsVersion，必须一致（乐观锁） */
    @Schema(description = "读到的 settingsVersion，必须一致（乐观锁）")
    private Integer version;
}

package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;

/**
 * 应用设置：settings 为期望值，live 为线上快照里的值（未发布过 / 没设置为空 Map），version 为乐观锁
 *
 * @param settings 应用期望设置
 * @param live 线上设置
 * @param version 设置版本号
 */
@Schema(description = "应用的期望设置与线上设置")
public record AppSettingsView(
        @Schema(description = "应用期望设置") Map<String, Object> settings,
        @Schema(description = "线上设置") Map<String, Object> live,
        @Schema(description = "设置版本号") Integer version) {
}

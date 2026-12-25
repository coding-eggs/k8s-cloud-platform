package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 按 URL 反查的结果：命中的规则行按 code 分组。
 *
 * <p>{@code totalRules} 是命中规则总数（= matched 里各组 rules 之和）；
 * 前端用它显示「命中 N 条」，并在为 0 时给空状态。
 *
 * @param method 待匹配的 HTTP 方法
 * @param path 待匹配的请求路径
 * @param totalRules 规则总数
 * @param matched 匹配到的权限分组
 */
@Schema(description = "根据请求方法和路径匹配到的权限分组")
public record PermissionMatchResponse(
        @Schema(description = "待匹配的 HTTP 方法") String method,
        @Schema(description = "待匹配的请求路径") String path,
        @Schema(description = "规则总数") int totalRules,
        @Schema(description = "匹配到的权限分组") List<PermissionGroup> matched) {
}

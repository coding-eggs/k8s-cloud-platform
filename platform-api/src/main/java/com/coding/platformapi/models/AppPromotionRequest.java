package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

/**
 * appId 和 releaseNo 指向不可变的来源发布。绑定只用于目标缺少的变量。
 *
 * @param tenantId 租户标识
 * @param appId 应用标识
 * @param releaseNo 来源发布版本号
 * @param targetAppId 目标应用标识
 * @param serviceKeys 选择晋级的服务键
 * @param envBindings 环境变量绑定关系
 * @param previewToken 预览结果校验令牌
 * @param note 晋级备注
 */
@Schema(description = "将来源应用的指定服务晋级到目标应用的请求")
public record AppPromotionRequest(
        @Schema(description = "租户标识") String tenantId,
        @Schema(description = "应用标识") String appId,
        @Schema(description = "来源发布版本号") Integer releaseNo,
        @Schema(description = "目标应用标识") String targetAppId,
        @Schema(description = "选择晋级的服务键") List<String> serviceKeys,
        @Schema(description = "环境变量绑定关系") Map<String,List<Map<String,Object>>> envBindings,
        @Schema(description = "预览结果校验令牌") String previewToken,
        @Schema(description = "晋级备注") String note) {}

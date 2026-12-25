package com.coding.platformapi.models;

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
public record AppPromotionRequest(String tenantId, String appId, Integer releaseNo, String targetAppId,
                                  List<String> serviceKeys, Map<String,List<Map<String,Object>>> envBindings,
                                  String previewToken, String note) {}

package com.coding.platformapi.models;

import java.util.List;
import java.util.Map;

/** appId 和 releaseNo 指向不可变的来源发布。绑定只用于目标缺少的变量。 */
public record AppPromotionRequest(String tenantId, String appId, Integer releaseNo, String targetAppId,
                                  List<String> serviceKeys, Map<String,List<Map<String,Object>>> envBindings,
                                  String previewToken, String note) {}

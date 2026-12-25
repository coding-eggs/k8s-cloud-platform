package com.coding.platformapi.models;

/**
 * 绑定复制草稿中的资源。服务键、字段路径、占位值和资源类型仍匹配时，才用目标资源名替换占位值。
 *
 * @param appId 应用标识
 * @param tenantId 租户标识
 * @param serviceKey 资源引用所属的服务键
 * @param path 引用字段路径
 * @param slotId 待绑定的槽位标识
 * @param targetValue 目标资源引用值
 */
public record AppCopyBindRequest(String appId, String tenantId, String serviceKey, String path,
                                 String slotId, String targetValue) {}

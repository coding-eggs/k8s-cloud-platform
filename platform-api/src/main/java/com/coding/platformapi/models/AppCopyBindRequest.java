package com.coding.platformapi.models;

/** 绑定复制草稿中的资源。服务键、字段路径、占位值和资源类型仍匹配时，才用目标资源名替换占位值。 */
public record AppCopyBindRequest(String appId, String tenantId, String serviceKey, String path,
                                 String slotId, String targetValue) {}

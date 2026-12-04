package com.coding.platformapi.models;

public record AppCopyBindRequest(String appId, String tenantId, String serviceKey, String path,
                                 String slotId, String targetValue) {}

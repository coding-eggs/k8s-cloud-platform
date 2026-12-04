package com.coding.platformapi.models;

/** releaseNo 为用户确认的线上版本，requestId 在同一次确认的重试之间保持不变。 */
public record AppCopyRequest(String appId, String tenantId, Integer releaseNo, String targetClusterId,
                             String targetNamespace, String name, String requestId) {}

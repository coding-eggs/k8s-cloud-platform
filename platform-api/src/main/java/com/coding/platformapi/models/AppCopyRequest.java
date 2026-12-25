package com.coding.platformapi.models;

/**
 * releaseNo 为用户确认的线上版本，requestId 在同一次确认的重试之间保持不变。
 *
 * @param appId 应用标识
 * @param tenantId 租户标识
 * @param releaseNo 源应用发布版本号
 * @param targetClusterId 目标集群标识
 * @param targetNamespace 目标命名空间
 * @param name 新应用名称
 * @param requestId 复制请求标识
 */
public record AppCopyRequest(String appId, String tenantId, Integer releaseNo, String targetClusterId,
                             String targetNamespace, String name, String requestId) {}

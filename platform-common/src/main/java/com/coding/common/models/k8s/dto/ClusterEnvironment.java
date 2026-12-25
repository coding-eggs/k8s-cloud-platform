package com.coding.common.models.k8s.dto;

/**
 * Lightweight cluster facts. A missing value means that part could not be verified.
 *
 * @param serverVersion Kubernetes 服务端版本
 * @param containerRuntime 容器运行时
 */
public record ClusterEnvironment(String serverVersion, String containerRuntime) {}

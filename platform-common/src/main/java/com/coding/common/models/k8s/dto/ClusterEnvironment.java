package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Lightweight cluster facts. A missing value means that part could not be verified.
 *
 * @param serverVersion Kubernetes 服务端版本
 * @param containerRuntime 容器运行时
 */
@Schema(description = "集群的 Kubernetes 服务端版本与容器运行时信息")
public record ClusterEnvironment(
        @Schema(description = "Kubernetes 服务端版本") String serverVersion,
        @Schema(description = "容器运行时") String containerRuntime) {}

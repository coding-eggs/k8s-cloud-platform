package com.coding.common.models.k8s.dto;

/** Lightweight cluster facts. A missing value means that part could not be verified. */
public record ClusterEnvironment(String serverVersion, String containerRuntime) {}

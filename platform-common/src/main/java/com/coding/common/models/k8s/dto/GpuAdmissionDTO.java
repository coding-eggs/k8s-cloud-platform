package com.coding.common.models.k8s.dto;

import java.util.List;

/** Webhook 的随机路径与网关标识只留在执行面。 */
public final class GpuAdmissionDTO {
    private GpuAdmissionDTO() {}
    public record Query(String clusterId) {}
    public record Entry(String host, Integer port) {}
    public record Hook(String namespace, String configuration, String name, String uid,
                       String host, Integer port, String state) {}
    public record Inspection(List<Hook> hooks, String error) {}
    public record Sync(List<String> verified, List<String> failed) {}
}

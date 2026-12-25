package com.coding.common.models.k8s.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One node observation. Missing samples and unverified physical card counts stay null. */
@Data
public class NodeGpuDTO {
    private String discovery;
    private String mode;
    private String product;
    private Long nominalGb;
    private Long memoryMiB;
    private String specId;
    private Map<String, Resource> resources = new LinkedHashMap<>();
    private String observedAt;
    private String cuda = "NOT_RUN";
    private List<String> reasons = new ArrayList<>();
    private Owner driver = new Owner();
    private Owner toolkit = new Owner();
    private List<DeviceMemory> devices = List.of();
    private String telemetry = "NO_SAMPLE";

    /** 将已请求的资源数量计入节点 GPU 视图。 */
    public void accountRequests(Map<String, Long> requests) {
        if (requests == null) {
            reasons.add("Pod 统计未提供设备请求");
            return;
        }
        resources.forEach((key, resource) -> {
            resource.setRequested(requests.getOrDefault(key, 0L));
            if ("WHOLE".equals(mode) && resource.getAllocatable() != null) {
                resource.setRemaining(Math.max(0, resource.getAllocatable() - resource.getRequested()));
            }
        });
    }

    /** 节点上的一项 GPU 资源。 */
    @Data
    public static class Resource {
        private String product;
        private Long nominalGb;
        private Long memoryMiB;
        private String driver;
        private Long capacity;
        private Long allocatable;
        private Long requested;
        private Long remaining;
    }

    /** 使用设备的归属信息。 */
    @Data
    public static class Owner {
        private String expected = "UNKNOWN";
        private String observed = "UNKNOWN";
        private String version;
        private String evidence;
    }

    @JsonIgnore
    private Set<String> boundContainers = Set.of();

    /**
     * 单个设备的显存观测结果。
     *
     * @param uuid 设备唯一标识
     * @param totalMiB 显存总量（MiB）
     * @param usedMiB 已用显存（MiB）
     * @param freeMiB 空闲显存（MiB）
     * @param sampledAt 采样时间
     * @param workloads 关联工作负载
     */
    public record DeviceMemory(String uuid, Long totalMiB, Long usedMiB, Long freeMiB, String sampledAt,
                               Set<String> workloads) {}
}

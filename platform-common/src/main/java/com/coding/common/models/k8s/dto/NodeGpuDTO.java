package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One node observation. Missing samples and unverified physical card counts stay null. */
@Schema(description = "单个节点的 GPU 资源与运行观测信息")
@Data
public class NodeGpuDTO {
    @Schema(description = "GPU 发现情况")
    private String discovery;
    @Schema(description = "GPU 工作模式")
    private String mode;
    @Schema(description = "GPU 型号")
    private String product;
    @Schema(description = "标称显存容量（GB）")
    private Long nominalGb;
    @Schema(description = "显存容量（MiB）")
    private Long memoryMiB;
    @Schema(description = "GPU 规格标识")
    private String specId;
    @Schema(description = "GPU 资源明细")
    private Map<String, Resource> resources = new LinkedHashMap<>();
    @Schema(description = "观测时间")
    private String observedAt;
    @Schema(description = "CUDA 信息")
    private String cuda = "NOT_RUN";
    @Schema(description = "观测结果的原因说明")
    private List<String> reasons = new ArrayList<>();
    @Schema(description = "驱动归属信息")
    private Owner driver = new Owner();
    @Schema(description = "工具包归属信息")
    private Owner toolkit = new Owner();
    @Schema(description = "设备明细")
    private List<DeviceMemory> devices = List.of();
    @Schema(description = "遥测信息")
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
    @Schema(name = "NodeGpuResource", description = "节点上单项 GPU 资源的容量与用量")
    public static class Resource {
        @Schema(description = "GPU 型号")
        private String product;
        @Schema(description = "标称显存容量（GB）")
        private Long nominalGb;
        @Schema(description = "显存容量（MiB）")
        private Long memoryMiB;
        @Schema(description = "驱动名称")
        private String driver;
        @Schema(description = "资源总量")
        private Long capacity;
        @Schema(description = "可分配量")
        private Long allocatable;
        @Schema(description = "已请求量")
        private Long requested;
        @Schema(description = "剩余量")
        private Long remaining;
    }

    /** 使用设备的归属信息。 */
    @Schema(description = "GPU 驱动或工具包的预期归属与实际归属")
    @Data
    public static class Owner {
        @Schema(description = "预期归属")
        private String expected = "UNKNOWN";
        @Schema(description = "实际观测到的归属")
        private String observed = "UNKNOWN";
        @Schema(description = "版本信息")
        private String version;
        @Schema(description = "归属判断依据")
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
    @Schema(description = "单个 GPU 设备的显存采样与关联工作负载")
    public record DeviceMemory(
            @Schema(description = "设备唯一标识") String uuid,
            @Schema(description = "显存总量（MiB）") Long totalMiB,
            @Schema(description = "已用显存（MiB）") Long usedMiB,
            @Schema(description = "空闲显存（MiB）") Long freeMiB,
            @Schema(description = "采样时间") String sampledAt,
            @Schema(description = "关联工作负载") Set<String> workloads) {}
}

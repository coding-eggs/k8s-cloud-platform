package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import java.util.List;
import java.util.Map;

/** 按设备组展示 GPU 规格、架构和验收状态。 */
@Schema(description = "按设备组展示的 GPU 规格、架构与验收结果")
@Data
public class GpuValidationView {
    @Schema(description = "验收分组键")
    private String groupKey;

    @Schema(description = "资源池")
    private String pool;

    @Schema(description = "GPU 规格标识")
    private String specId;

    @Schema(description = "GPU 型号")
    private String product;

    @Schema(description = "设备架构")
    private String architecture;

    @Schema(description = "官方状态")
    private String officialStatus;

    @Schema(description = "官方状态来源")
    private String officialSource;

    @Schema(description = "验收范围")
    private String scope;
    @Schema(description = "分组内节点")
    private List<String> nodes;
    @Schema(description = "验收基线")
    private Map<String,String> baseline;
    @Schema(description = "验收状态")
    private String status;

    @Schema(description = "验收记录标识")
    private String id;

    @Schema(description = "代表节点")
    private String representative;

    @Schema(description = "设备唯一标识")
    private String deviceUuid;

    @Schema(description = "镜像引用")
    private String image;

    @Schema(description = "驱动版本")
    private String driverVersion;

    @Schema(description = "工具包版本")
    private String toolkitVersion;

    @Schema(description = "插件版本")
    private String pluginVersion;

    @Schema(description = "Operator 版本")
    private String operatorVersion;

    @Schema(description = "验收任务名称")
    private String jobName;

    @Schema(description = "验收任务 UID")
    private String jobUid;

    @Schema(description = "实测 GPU 型号")
    private String actualProduct;

    @Schema(description = "计算验证结果")
    private String computation;

    @Schema(description = "结束时间")
    private String finishedAt;

    @Schema(description = "验收结果说明")
    private String message;
    @Schema(description = "验收尝试次数")
    private Integer attempt;
    /**
     * 验收结果的查询条件。
     *
     * @param clusterId 集群标识
     * @param groupKey 验收分组键
     * @param id 验收记录标识
     */
    @Schema(name = "GpuValidationQuery", description = "按集群、设备分组或记录标识查询 GPU 验收结果")
    public record Query(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "验收分组键") String groupKey,
            @Schema(description = "验收记录标识") String id) {}
}

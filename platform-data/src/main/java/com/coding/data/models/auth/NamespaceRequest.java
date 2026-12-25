package com.coding.data.models.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonIgnore;

/** 保存命名空间申请的租户、申请人、目标集群和配额变更信息。 */
@Schema(description = "命名空间申请内容、审核与执行信息")
@Data
public class NamespaceRequest {
    @Schema(description = "申请记录标识")
    private String id;
    @Schema(description = "租户标识")
    private String tenantId;
    @Schema(description = "租户名称")
    private String tenantName;
    @Schema(description = "申请人")
    private String applicant;
    @Schema(description = "申请类型")
    private String kind;
    @Schema(description = "命名空间分配记录标识")
    private String allocationId;
    @Schema(description = "命名空间名称")
    private String namespace;
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "申请用途")
    private String purpose;
    @Schema(description = "到期时间")
    private Long expiresAt;
    @Schema(description = "配额项键")
    private String quotaKey;
    @Schema(description = "申请前的基准值")
    private BigDecimal baseline;
    @Schema(description = "申请的目标值")
    private BigDecimal targetValue;
    @Schema(description = "审批通过的值")
    private BigDecimal approvedValue;
    @Schema(description = "配额申请明细")
    private List<QuotaItem> quotaItems;
    @JsonIgnore
    private String quotaItemsJson;

    /**
     * 单项配额的原值与目标值。
     *
     * @param key 配额项键
     * @param baseline 申请前的基准值
     * @param targetValue 申请的目标值
     * @param approvedValue 审批通过的值
     */
    @Schema(description = "命名空间配额申请项的基准值、目标值与审批值")
    public record QuotaItem(
            @Schema(description = "配额项键") String key,
            @Schema(description = "申请前的基准值") BigDecimal baseline,
            @Schema(description = "申请的目标值") BigDecimal targetValue,
            @Schema(description = "审批通过的值") BigDecimal approvedValue) {}

    /**
     * 按设备规格记录的 GPU 申请量。
     *
     * @param specId GPU 规格标识
     * @param targetValue 申请的目标值
     * @param baseline 申请前的基准值
     * @param product GPU 型号
     * @param nominalGb 标称显存容量（GB）
     * @param resourceKey 配额资源键
     * @param mode 配额模式
     * @param used 已用配额
     * @param namespaceUid 命名空间 UID
     * @param revision 配额修订版本
     */
    @Schema(description = "命名空间申请中按规格记录的 GPU 配额变更")
    public record GpuItem(
            @Schema(description = "GPU 规格标识") String specId,
            @Schema(description = "申请的目标值") BigDecimal targetValue,
            @Schema(description = "申请前的基准值") Long baseline,
            @Schema(description = "GPU 型号") String product,
            @Schema(description = "标称显存容量（GB）") Long nominalGb,
            @Schema(description = "配额资源键") String resourceKey,
            @Schema(description = "配额模式") String mode,
            @Schema(description = "已用配额") Long used,
            @Schema(description = "命名空间 UID") String namespaceUid,
            @Schema(description = "配额修订版本") Long revision) {}
    @Schema(description = "GPU 申请明细")
    private List<GpuItem> gpuItems;
    @JsonIgnore
    private String gpuItemsJson;
    @JsonIgnore
    private String gpuNamespaceUid;

    @Schema(description = "审核人")
    private String reviewer;
    @Schema(description = "原因说明")
    private String reason;
    @Schema(description = "申请状态")
    private String status;
    @Schema(description = "创建时间")
    private Date createdAt;
    @Schema(description = "审核时间")
    private Date reviewedAt;
    @Schema(description = "执行错误信息")
    private String executionError;
    @Schema(description = "执行人")
    private String executor;
    @Schema(description = "执行尝试次数")
    private int executionAttempt;
    @Schema(description = "来源申请标识")
    private String sourceRequestId;
    @Schema(description = "集群名称")
    private String clusterName;
    @Schema(description = "上次到期时间")
    private Long previousExpiresAt;
}

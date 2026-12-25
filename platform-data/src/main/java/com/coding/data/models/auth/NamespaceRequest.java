package com.coding.data.models.auth;

import lombok.Data;
import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonIgnore;

/** 保存命名空间申请的租户、申请人、目标集群和配额变更信息。 */
@Data
public class NamespaceRequest {
    private String id;
    private String tenantId;
    private String tenantName;
    private String applicant;
    private String kind;
    private String allocationId;
    private String namespace;
    private String clusterId;
    private String purpose;
    private Long expiresAt;
    private String quotaKey;
    private BigDecimal baseline;
    private BigDecimal targetValue;
    private BigDecimal approvedValue;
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
    public record QuotaItem(String key, BigDecimal baseline, BigDecimal targetValue, BigDecimal approvedValue) {}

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
    public record GpuItem(String specId, BigDecimal targetValue, Long baseline, String product, Long nominalGb,
                          String resourceKey, String mode, Long used, String namespaceUid, Long revision) {}
    private List<GpuItem> gpuItems;
    @JsonIgnore
    private String gpuItemsJson;
    @JsonIgnore
    private String gpuNamespaceUid;

    private String reviewer;
    private String reason;
    private String status;
    private Date createdAt;
    private Date reviewedAt;
    private String executionError;
    private String executor;
    private int executionAttempt;
    private String sourceRequestId;
    private String clusterName;
    private Long previousExpiresAt;
}

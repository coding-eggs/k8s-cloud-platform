package com.coding.data.models.auth;

import lombok.Data;
import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import com.fasterxml.jackson.annotation.JsonIgnore;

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

    public record QuotaItem(String key, BigDecimal baseline, BigDecimal targetValue, BigDecimal approvedValue) {}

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

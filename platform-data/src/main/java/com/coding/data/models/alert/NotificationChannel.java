package com.coding.data.models.alert;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/** 通知方式（表 platform_notification_channel）。config 是 JSON 串，敏感字段已加密。 */
@Schema(description = "告警通知渠道配置")
@Data
public class NotificationChannel {
    @Schema(description = "通知渠道标识")
    private String id;
    /** 写进 label，K8s label 合法，全局唯一 */
    @Schema(description = "全局唯一的通知渠道编码")
    private String code;
    @Schema(description = "渠道名称")
    private String name;
    /** EMAIL（本轮唯一） */
    @Schema(description = "EMAIL（本轮唯一）")
    private String type;
    /** JSON 串 */
    @Schema(description = "JSON 串")
    private String config;
    /** null = 全局；非空 = 该租户专用 */
    @Schema(description = "租户标识，空值表示全局渠道")
    private String tenantId;
    @Schema(description = "是否为默认项")
    private Boolean isDefault;
    @Schema(description = "是否启用")
    private Boolean enabled;
    @Schema(description = "创建时间")
    private Date createdAt;
    @Schema(description = "更新时间")
    private Date updatedAt;
}

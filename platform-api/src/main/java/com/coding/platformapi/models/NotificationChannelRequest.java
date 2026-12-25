package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** 通知方式的新建/修改请求。config 里密码是**明文**（service 负责加密）。 */
@Schema(description = "通知渠道创建或更新请求")
@Data
public class NotificationChannelRequest {
    @Schema(description = "渠道编码")
    private String code;
    @Schema(description = "渠道名称")
    private String name;
    /** EMAIL（本轮唯一） */
    @Schema(description = "EMAIL（本轮唯一）")
    private String type;
    @Schema(description = "渠道配置")
    private Map<String, String> config;
    /** null = 全局 */
    @Schema(description = "租户标识，空值表示全局渠道")
    private String tenantId;
    @Schema(description = "是否为默认项")
    private Boolean isDefault;
    @Schema(description = "是否启用")
    private Boolean enabled;
}

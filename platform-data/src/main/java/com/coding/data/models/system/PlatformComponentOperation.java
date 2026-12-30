package com.coding.data.models.system;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/**
 * 一次组件安装/升级操作（表 platform_component_operation，S3.6）。
 *
 * <p>它不是"组件安装状态"表 —— 装没装仍由 S1.2 的探测回答；这张表只回答
 * "这次动作为什么失败 / 做到哪一步"。
 */
@Schema(description = "集群组件安装或升级的操作记录")
@Data
public class PlatformComponentOperation {

    @Schema(description = "组件操作记录标识")
    private Long id;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "组件编码")
    private String componentCode;

    /** 记录提交的操作编码，复用外部 GPU 能力只在平台记账。 */
    @Schema(description = "操作类型（INSTALL 安装、UPGRADE 升级、EDIT 兼容编辑、REUSE 复用、UNINSTALL 卸载）")
    private String action;

    /** 本次使用的画像（MANAGEMENT / BUSINESS） */
    @Schema(description = "本次使用的画像（MANAGEMENT / BUSINESS）")
    private String profile;

    @Schema(description = "操作前版本")
    private String fromVersion;

    /** 目标 chart 版本 */
    @Schema(description = "目标 chart 版本")
    private String toVersion;

    /** 本次涉及的 release 名（JSON 数组） */
    @Schema(description = "本次涉及的 release 名（JSON 数组）")
    private String releaseNames;

    /** 最终合并后的 values（升级时复用） */
    @Schema(description = "安装时合并的 values，升级时复用。卸载不保存表单")
    private String valuesSnapshot;

    /** PENDING / RUNNING / SUCCESS / FAILED / UNKNOWN */
    @Schema(description = "状态（PENDING / RUNNING / SUCCESS / FAILED / UNKNOWN / CANCELED / PARTIAL），PARTIAL 表示仅部分发布已卸载")
    private String status;

    @Schema(description = "操作结果说明")
    private String message;

    /** helm 输出去敏后的尾部 */
    @Schema(description = "helm 输出去敏后的尾部")
    private String logTail;

    @Schema(description = "操作人")
    private String operator;

    @Schema(description = "开始时间")
    private Date startedAt;

    @Schema(description = "结束时间")
    private Date finishedAt;
}

package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 一条 Kubernetes 事件（core/v1 Event 的精简视图）。
 *
 * <p>排序与展示时间都用 {@code lastTimestamp}（可能为空时退到 {@code metadata.creationTimestamp}），
 * {@code count} 是同一事件被聚合的次数。
 */
@Schema(description = "与应用资源关联的 Kubernetes 事件")
@Data
public class AppEventDTO {

    /** Normal / Warning */
    @Schema(description = "类型（Normal / Warning）")
    private String type;

    @Schema(description = "事件所属阶段")
    private String stage;
    @Schema(description = "关联资源 UID")
    private String objectUid;
    @Schema(description = "原因说明")
    private String reason;

    @Schema(description = "事件内容")
    private String message;

    /** 事件挂在谁身上：Pod / ReplicaSet / Deployment / StatefulSet / Service ... */
    @Schema(description = "事件挂在谁身上：Pod / ReplicaSet / Deployment / StatefulSet / Service ...")
    private String objectKind;

    @Schema(description = "关联资源名称")
    private String objectName;

    @Schema(description = "事件发生次数")
    private Integer count;

    @Schema(description = "最近一次发生时间")
    private String lastTimestamp;

    @Schema(description = "首次发生时间")
    private String firstTimestamp;

    /**
     * 服务 key 来自当前对象的 app-node 标签。历史对象缺少标签时由 platform-api 按对象名补全。
     */
    @Schema(description = "服务 key 来自当前对象的 app-node 标签")
    private String serviceKey;
}

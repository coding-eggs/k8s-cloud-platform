package com.coding.common.models.app;

import lombok.Data;

/**
 * 一条 Kubernetes 事件（core/v1 Event 的精简视图）。
 *
 * <p>排序与展示时间都用 {@code lastTimestamp}（可能为空时退到 {@code metadata.creationTimestamp}），
 * {@code count} 是同一事件被聚合的次数。
 */
@Data
public class AppEventDTO {

    /** Normal / Warning */
    private String type;

    private String stage;
    private String objectUid;
    private String reason;

    private String message;

    /** 事件挂在谁身上：Pod / ReplicaSet / Deployment / StatefulSet / Service ... */
    private String objectKind;

    private String objectName;

    private Integer count;

    private String lastTimestamp;

    private String firstTimestamp;

    /**
     * 服务 key 来自当前对象的 app-node 标签。历史对象缺少标签时由 platform-api 按对象名补全。
     */
    private String serviceKey;
}

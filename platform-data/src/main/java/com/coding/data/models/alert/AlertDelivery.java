package com.coding.data.models.alert;

import lombok.Data;

import java.util.Date;

/** 一条告警 × 一个渠道 × 一个状态 = 一次投递（表 platform_alert_delivery）。 */
@Data
public class AlertDelivery {
    private Long id;
    private Long eventId;
    /** 领取时核对事件所属集群，投递表通过 event_id 关联，不重复存储该字段。 */
    private String clusterId;
    private String channelCode;
    /** 投递时的告警状态 firing/resolved */
    private String alertStatus;
    /** PENDING/SENT/FAILED/UNKNOWN，UNKNOWN 表示无法确认是否已交给发送器。 */
    private String status;
    private Integer attempts;
    private String lastError;
    private Date createdAt;
    private Date sentAt;
}

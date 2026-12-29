package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

/** 已提交的权限变更或手动重载的刷新状态，通知成功不代表每个实例都完成了重载。 */
@Schema(name = "Refresh", description = "权限规则刷新状态，PENDING 表示仍待刷新，无需重复写入")
public enum PermissionRefresh {
    /** 本次变更不涉及 API 域，无需刷新接口权限规则。 */
    NOT_REQUIRED,
    /** 本地规则已就绪，网关和 API 两个频道均有订阅者。 */
    NOTIFIED,
    /** 本地刷新或任一频道的投递未能确认，等待定时刷新或手动重载。 */
    PENDING
}

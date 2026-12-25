package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Map;

/**
 * 一个服务的期望配置；kind 由端口推导（有端口 SERVICE，无端口 WORKER）。
 * ingressPort：网关方式分到的对外端口（锁在分配表里，不在 desired 里）；没有为 null。
 *
 * @param key 服务键
 * @param kind 根据端口推导的服务类型
 * @param desired 服务期望配置
 * @param pendingDelete 是否待删除
 * @param version 乐观锁版本号
 * @param ingressPort 入口端口
 */
@Schema(description = "应用服务的期望配置与编辑版本")
public record AppServiceView(
        @Schema(description = "服务键") String key,
        @Schema(description = "根据端口推导的服务类型") String kind,
        @Schema(description = "服务期望配置") Map<String, Object> desired,
        @Schema(description = "是否待删除") boolean pendingDelete,
        @Schema(description = "乐观锁版本号") Integer version,
        @Schema(description = "入口端口") Integer ingressPort) {
}

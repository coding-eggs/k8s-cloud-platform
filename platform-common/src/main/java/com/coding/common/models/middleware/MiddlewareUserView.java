package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 中间件实例里的一个账号（列表项）。
 *
 * <p>{@code builtin=true} = 各家的内置账号（MySQL root / PG 应用账号 / RabbitMQ 默认用户 /
 * ES elastic / Milvus root / Kafka、Nacos 无内置账号），**不可删除、只能改口令**。
 */
@Schema(description = "中间件实例账号列表项")
@Data
public class MiddlewareUserView {

    @Schema(description = "用户名")
    private String username;

    /** 预设角色（只读 / 读写 / 管理员…），由各适配器声明；没有角色概念的实例为 null */
    @Schema(description = "预设角色（只读 / 读写 / 管理员…），由各适配器声明；没有角色概念的实例为 null")
    private String role;

    @Schema(description = "是否为内置账号")
    private boolean builtin;

    /** 口令在哪个 Secret 的哪个键（不返回明文） */
    @Schema(description = "口令在哪个 Secret 的哪个键（不返回明文）")
    private String secretName;

    @Schema(description = "Secret 中的数据键")
    private String secretKey;
}

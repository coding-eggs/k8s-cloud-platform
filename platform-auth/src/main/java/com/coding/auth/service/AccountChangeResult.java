package com.coding.auth.service;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 一次自助账号操作的结果。
 *
 * @param sessionsKilled 按用户名从会话索引中查到并执行删除的会话数，未查到时为 0。
 * @param reloginRequired 调用方要不要把用户送回登录页。改密码是 {@code false}（当前这台留着），
 *                        改资料是 {@code true}（昵称/邮箱在 token 里，不重登就一直显示旧值）
 */
@Schema(description = "用户自助修改账号信息的处理结果")
public record AccountChangeResult(
        @Schema(description = "按用户名从会话索引中查到并执行删除的会话数，未查到时为 0") int sessionsKilled,
        @Schema(description = "调用方要不要把用户送回登录页") boolean reloginRequired) {
}

package com.coding.auth.controller;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.auth.service.AccountChangeResult;
import com.coding.auth.service.AccountService;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * **自助**账号端点：改自己的密码、改自己的资料。
 *
 * <p>⚠️ 路径刻意挂在 {@code /user/**} 下（与 {@code /user/login}、{@code /user/me} 同族），
 * 但**不能**进 {@code ignore-urls} —— 这两个都得带着有效的 HttpOnly 会话才让调。
 * 与 {@code /user/login} 不冲突：那条是表单登录的 {@code loginProcessingUrl}，
 * 由 {@code UsernamePasswordAuthenticationFilter} 精确匹配，不进控制器。
 *
 * <p>⚠️ 会话从**请求**里取（{@code HttpSession}），不是从 token 里 ——
 * 这里的根凭证就是那个 Redis 会话（见 {@code SessionController} 的说明）。
 */
@RequiredArgsConstructor
@RestController
@RequestMapping("/user")
@Tag(name = "我的账号", description = "自助改密码 / 改资料（改**自己**的；管理端改别人在 platform-api）")
public class AccountController {

    private final AccountService account;

    /**
     * 改我自己的密码。
     *
     * @param req 请求参数
     * @param request 当前 HTTP 请求
     * @return 统一响应，数据类型为 AccountChangeResult
     */
    @PostMapping("/password")
    @Operation(summary = "改我自己的密码",
            description = "必带原密码。成功后**踢掉我名下其它设备的会话**，当前这台保留（不用重登）。"
                    + "⚠️ 已签发的 access token 是自包含 JWT，最长还能再用 2 小时 —— 这只是「续不了期」。")
    @Auditable(action = AuditAction.ACCOUNT_PASSWORD)
    public ResponseData<AccountChangeResult> changePassword(@RequestBody PasswordRequest req,
                                                            HttpServletRequest request) {
        // 从认证上下文确定账号，改密后只保留能从请求中识别出的当前会话。
        return new ResponseData<>(account.changePassword(currentUsername(),
                req.oldPassword(), req.newPassword(), currentSessionId(request)));
    }

    /**
     * 改我自己的资料（昵称 / 邮箱）。
     *
     * @param req 请求参数
     * @param request 当前 HTTP 请求
     * @return 统一响应，数据类型为 AccountChangeResult
     */
    @PostMapping("/profile")
    @Operation(summary = "改我自己的资料（昵称 / 邮箱）",
            description = "昵称与邮箱留空 = 清掉（界面回落到用户名）。成功后**全部会话都踢掉**"
                    + "（含当前这台），调用方要回登录页 —— 这两个字段在 token 里，不重登就一直显示旧值。")
    @Auditable(action = AuditAction.ACCOUNT_PROFILE)
    public ResponseData<AccountChangeResult> updateProfile(@RequestBody ProfileRequest req,
                                                           HttpServletRequest request) {
        // 只修改当前登录账号，资料更新后连同本次请求的会话一起失效。
        return new ResponseData<>(account.updateProfile(currentUsername(),
                req.displayName(), req.email(), currentSessionId(request)));
    }

    /** 当前登录用户名 —— 就是 {@code SecurityUser} 的 username（Redis 会话索引也是按它建的）。 */
    private static String currentUsername() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated()) {
            throw new CloudPlatformException(EnumResponseType.USER_UN_LOGIN);
        }
        return auth.getName();
    }

    /**
     * 当前这台设备的会话 id —— 改密码时不踢它。
     * 取不到（理论上有会话才进得来）就返回 null = 谁都别留，宁可多踢也别漏踢。
     */
    private static String currentSessionId(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null ? null : session.getId();
    }

    /**
     * 原密码必须通过校验。新密码至少 8 位，且不能与原密码相同。
     *
     * @param oldPassword 当前密码
     * @param newPassword 待设置的新密码
     */
    @Schema(description = "校验当前密码并设置新密码的请求")
    public record PasswordRequest(
            @Schema(description = "当前密码") String oldPassword,
            @Schema(description = "待设置的新密码") String newPassword) {
    }

    /**
     * 昵称和邮箱先去除首尾空白，长度上限分别为 64 和 128。省略或留空会清除原值。
     *
     * @param displayName 用户显示名称
     * @param email 用户邮箱
     */
    @Schema(description = "用户昵称与邮箱更新请求")
    public record ProfileRequest(
            @Schema(description = "用户显示名称") String displayName,
            @Schema(description = "用户邮箱") String email) {
    }
}

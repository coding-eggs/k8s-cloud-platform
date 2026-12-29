package com.coding.auth.config;

import com.coding.auth.client.PlatformClientSettings;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.util.StringUtils;

/**
 * 令牌签发时，先按认证主体类型判断是否有登录用户，再按客户端是否内置选择用户声明。
 * 客户端的签名和加密设置独立于用户分类，由编码器处理。
 */
public final class TokenClaimsPolicy {

    /** 根据客户端和认证主体选择用户声明的写入范围。 */
    public enum Kind {
        /** 内置客户端的登录用户，签发时写入平台用户信息和适用的租户上下文。 */
        PLATFORM_USER,
        /** 外部客户端的登录用户，额外提供显示名，不写入平台角色、租户和权限信息。 */
        EXTERNAL_USER,
        /** 认证主体未使用 Spring Security 的 {@code User} 类型，跳过用户查询和用户声明填充。 */
        NO_USER
    }

    private TokenClaimsPolicy() {
    }

    /** 判定当前签发场景使用的令牌声明策略。 */
    public static Kind classify(RegisteredClient client, Object principal) {
        // 这里按主体类型分类。即使是内置客户端，主体不是 User 时也走 NO_USER 分支。
        if (!(principal instanceof User)) {
            return Kind.NO_USER;
        }
        return PlatformClientSettings.isBuiltin(client) ? Kind.PLATFORM_USER : Kind.EXTERNAL_USER;
    }

    /** 外部 token 的 name：显示名为空时回落用户名 */
    public static String externalDisplayName(String displayName, String username) {
        return StringUtils.hasText(displayName) ? displayName : username;
    }
}

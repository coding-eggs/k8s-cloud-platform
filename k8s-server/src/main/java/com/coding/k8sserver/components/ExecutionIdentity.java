package com.coding.k8sserver.components;

import com.coding.common.components.jwt.PermissionAuthorityNames;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static com.coding.common.components.jwt.PlatformJwtAuthenticationConverter.PLATFORM_AUTHORITY_PREFIX;
import static com.coding.common.components.jwt.PlatformJwtAuthenticationConverter.PLATFORM_SCOPE_AUTHORITY;

/** Gateway 和 API 校验业务授权。执行端从已验签的身份中选择访问边界，忽略内嵌权限。 */
@Component
public final class ExecutionIdentity {
    private final String dataKey;
    private final PlatformJwtAuthenticationConverter currentAccess;

    /**
     * 执行身份转换和敏感操作复核从同一个 JWT 字段读取用户信息。复核时通过权限服务重新解析当前权限。
     *
     * @param dataKey JWT 中存放用户及租户信息的声明名
     * @param permissions 敏感操作复核时使用的权限解析服务
     */
    public ExecutionIdentity(@Value("${jwt.data-key:data}") String dataKey, PermissionClosureService permissions) {
        this.dataKey = dataKey;
        this.currentAccess = new PlatformJwtAuthenticationConverter(dataKey, permissions);
    }

    /** 将认证信息转换为执行面使用的身份表示。 */
    public JwtAuthenticationToken convert(Jwt jwt) {
        if (!(jwt.getClaim(dataKey) instanceof Map<?, ?> data)
                || !(data.get("username") instanceof String username) || username.isBlank()) {
            throw new InvalidBearerTokenException("缺少用户身份");
        }

        HashSet<GrantedAuthority> authorities = new HashSet<GrantedAuthority>();
        if (data.get("tenantInfo") != null) {
            if (!(data.get("tenantInfo") instanceof Map<?, ?> tenant)
                    || !(tenant.get("tenantId") instanceof String id) || id.isBlank()) {
                throw new InvalidBearerTokenException("租户身份无效");
            }
            // 即使签名中有平台角色，切入租户也只能使用该租户的 SA。
        } else if (data.get("platformRoles") instanceof List<?> roles) {
            for (Object role : roles) {
                if (!(role instanceof String code) || code.isBlank()) {
                    throw new InvalidBearerTokenException("平台角色无效");
                }
                authorities.add(new SimpleGrantedAuthority(PLATFORM_AUTHORITY_PREFIX + code));
            }
            if (!authorities.isEmpty()) {
                authorities.add(new SimpleGrantedAuthority(PLATFORM_SCOPE_AUTHORITY));
            }
        }
        return new JwtAuthenticationToken(jwt, authorities, username);
    }

    /** 用原始签名身份复核敏感操作，保留当前代管标记供终端审计使用。 */
    public Authentication recheck(Authentication auth, String permission) {
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof Jwt jwt)) {
            return null;
        }
        try {
            AbstractAuthenticationToken current = currentAccess.convert(jwt);
            SimpleGrantedAuthority required = new SimpleGrantedAuthority(PermissionAuthorityNames.perm(permission));
            return current.getAuthorities().contains(required) ? current : null;
        } catch (InvalidBearerTokenException denied) {
            return null;
        }
    }
}

package com.coding.common.components.jwt;

import com.coding.common.exception.FailureDiagnostics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;

import java.util.HashSet;
import java.util.Map;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import java.util.Set;

/** JWT identifies the user and view. Only the resolver can grant roles or permissions. */
@Slf4j
public class PlatformJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {
    public static final String DELEGATED_VIEW = "DELEGATED_VIEW";
    public static final String PLATFORM_AUTHORITY_PREFIX = "PLATFORM:";
    public static final String PLATFORM_SCOPE_AUTHORITY = "PLATFORM_SCOPE";
    private final String dataKey;
    private final JwtPermissionResolver permissionResolver;
    private final JwtGrantedAuthoritiesConverter defaultConverter = new JwtGrantedAuthoritiesConverter();

    public PlatformJwtAuthenticationConverter(String dataKey, JwtPermissionResolver permissionResolver) {
        this.dataKey = dataKey;
        this.permissionResolver = permissionResolver;
    }

    /**
     * 将 Jwt 转换为 集群资源对象。
     *
     * @return 转换后的 AbstractAuthenticationToken
     */
    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        Set<GrantedAuthority> authorities = new HashSet<>(defaultConverter.convert(jwt));
        // 没有平台身份数据时只保留默认授权，不解析平台角色或租户权限。
        if (!(jwt.getClaim(dataKey) instanceof Map<?, ?> data)) {
            return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
        }
        String username = data.get("username") instanceof String name && !name.isBlank() ? name : jwt.getSubject();
        Object tenantInfo = data.get("tenantInfo");
        String tenant = null;
        if (tenantInfo != null) {
            if (!(tenantInfo instanceof Map<?, ?> map) || !(map.get("tenantId") instanceof String id) || id.isBlank()) {
                throw new InvalidBearerTokenException("租户身份无效");
            }
            tenant = id;
        }
        AuthorizationView current;
        try {
            // 每次按当前账号和租户重新解析权限，不采用令牌中的历史权限。
            current = permissionResolver.view(username, tenant);
        } catch (RuntimeException e) {
            log.error("无法确认当前账号权限", FailureDiagnostics.diagnostic(e));
            throw new InvalidBearerTokenException("暂时无法确认权限");
        }
        if (current == null) {
            throw new InvalidBearerTokenException("账号或当前视图已失效，请重新选择");
        }
        if (tenant != null && current.requiresDelegation()) {
            authorities.add(new SimpleGrantedAuthority(DELEGATED_VIEW));
        }
        if (tenant == null && !current.platformRoles().isEmpty()) {
            authorities.add(new SimpleGrantedAuthority(PLATFORM_SCOPE_AUTHORITY));
            for (String role : current.platformRoles()) {
                authorities.add(new SimpleGrantedAuthority(PLATFORM_AUTHORITY_PREFIX + role));
            }
        }
        for (String code : tenant == null ? current.permissions() : AuthorizationView.tenantCodes(current.permissions())) {
            authorities.add(new SimpleGrantedAuthority(PermissionAuthorityNames.perm(code)));
        }
        return new JwtAuthenticationToken(jwt, authorities, jwt.getSubject());
    }
}

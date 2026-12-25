package com.coding.platformapi.services;

import com.coding.common.components.jwt.PermissionAuthorityNames;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.TokenUserInfo;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 为应用执行建立授权上下文并核对权限与命名空间分配。 */
@Component
@RequiredArgsConstructor
class AppExecutionAuthorization {
    private final JwtDecoder decoder;
    private final AuthContext auth;
    private final PermissionClosureService permissions;
    private final PlatformTenantNamespaceMapper allocations;

    /** 应用执行授权检查未通过。 */
    static final class Denied extends CloudPlatformException {
        Denied(String message) { super(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, message); }
    }

    @Value("${jwt.data-key:data}")
    private String dataKey = "data";

    /** 使用完毕后需要关闭的执行授权上下文。 */
    interface Scope extends AutoCloseable {
        /** 结束当前发布授权上下文。 */
        @Override void close();
    }

    // 后台阶段没有请求过滤器。按当前权限恢复发起人的视图，退出时归还工作线程原来的上下文。
    Scope open(String bearer, PlatformApplication app) {
        Authentication identity = check(bearer, app);
        SecurityContext previous = SecurityContextHolder.getContext();
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(identity);
        SecurityContextHolder.setContext(context);
        return () -> SecurityContextHolder.setContext(previous);
    }

    /** 复核应用执行所需的身份、权限及原分配关系。 */
    Authentication check(String bearer, PlatformApplication app) {
        try {
            if (bearer == null || !bearer.regionMatches(true, 0, "Bearer ", 0, 7)) {
                throw new Denied("发布凭据无效，请重新授权");
            }
            Jwt jwt = decoder.decode(bearer.substring(7).trim());
            if (jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(Instant.now())) {
                throw new Denied("发布凭据已过期，请重新授权");
            }
            AbstractAuthenticationToken identity =
                    new PlatformJwtAuthenticationConverter(dataKey, permissions).convert(jwt);
            TokenUserInfo user = auth.current(identity);
            String tenant = user == null || user.getTenantInfo() == null ? null : user.getTenantInfo().getTenantId();
            // 执行时再次检查当前用户和授权范围，不能只依赖提交时的身份。
            if (user == null || (user.getTenantInfo() != null && (!StringUtils.hasText(tenant) || !tenant.equals(app.getTenantId())))
                    || identity.getAuthorities().stream().noneMatch(a ->
                        PermissionAuthorityNames.perm("tenant:application:write").equals(a.getAuthority()))) {
                throw new Denied("当前账号已无权发布此应用");
            }
            // 分配 ID 和命名空间 UID 必须同时匹配，重新分配或同名重建后都不能沿用原发布授权。
            PlatformTenantNamespace allocation =
                    allocations.selectByTenantClusterNs(app.getTenantId(), app.getClusterId(), app.getNamespace());
            // 使用原分配标识和命名空间 UID 识别执行目标，防止空间重建后沿用旧权限。
            if (allocation == null || !StringUtils.hasText(app.getAllocationId()) || !StringUtils.hasText(app.getNamespaceUid())
                    || !app.getAllocationId().equals(allocation.getId()) || !app.getNamespaceUid().equals(allocation.getNamespaceUid())) {
                throw new Denied("应用原命名空间分配已失效或变更，请核对归属");
            }
            return identity;
        } catch (Denied denied) {
            throw denied;
        } catch (RuntimeException unavailable) {
            throw new Denied("无法确认发布凭据或授权，请重新登录后继续");
        }
    }
}

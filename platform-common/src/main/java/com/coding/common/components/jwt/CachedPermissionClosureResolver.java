package com.coding.common.components.jwt;

import com.coding.common.components.cache.RedisJsonCache;
import org.springframework.util.StringUtils;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.List;

/** Cache each direct view independently. Delegated access depends on the current base view. */
public class CachedPermissionClosureResolver implements JwtPermissionResolver {
    private static final TypeReference<AuthorizationView> TYPE = new TypeReference<>() {};
    private final PermissionClosureService closureService;
    private final RedisJsonCache cache;
    private final Duration ttl;

    public CachedPermissionClosureResolver(PermissionClosureService closureService, RedisJsonCache cache, Duration ttl) {
        this.closureService = closureService;
        this.cache = cache;
        this.ttl = ttl;
    }

    /**
     * 构造权限缓存键。
     *
     * @param username 权限所属的用户名，其长度一并写入缓存键以区分字段边界
     * @param tenantId 租户范围的标识，传 {@code null} 表示平台范围
     */
    public static String key(String username, String tenantId) {
        return "perm:view:" + username.length() + ":" + username + (tenantId == null ? ":platform" : ":tenant:" + tenantId);
    }

    /**
     * 构造租户范围的权限缓存键。
     *
     * @param tenantId 租户标识
     */
    public static String tenantKey(String tenantId) {
        return "perm:tenant-enabled:" + tenantId;
    }

    /**
     * 读取当前身份对应的授权视图。
     *
     * @param tenantId 租户标识
     */
    @Override
    public AuthorizationView view(String username, String tenantId) {
        if (!StringUtils.hasText(username)) {
            return null;
        }
        // 按用户和租户缓存直接授权，未命中时只加载该范围内的角色与权限。
        AuthorizationView direct =
                cache.guardedGet(key(username, tenantId), ttl, TYPE, () -> closureService.directView(username, tenantId));
        if (direct == null || !direct.requiresDelegation()) {
            return direct;
        }
        if (tenantId == null) {
            return null;
        }
        // 代管时租户缓存不复制平台角色权限，撤销平台角色只需清理平台授权缓存。
        // 停用的租户不接受代管，先单独查询其启用状态。
        boolean enabled = cache.guardedGet(tenantKey(tenantId), ttl, new TypeReference<Boolean>() {},
                () -> closureService.enabledTenant(tenantId));
        // 重新取平台授权视图，只有持有平台角色时才提取其中的租户权限码。
        return enabled ? AuthorizationView.delegated(view(username, null)) : null;
    }

    /**
     * 解析当前身份的权限集合。
     *
     * @param tenantId 租户标识
     */
    @Override
    public List<String> resolve(String username, String tenantId) {
        AuthorizationView current = view(username, tenantId);
        return current == null ? List.of() : current.permissions();
    }
}

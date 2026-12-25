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

    public static String key(String username, String tenantId) {
        return "perm:view:" + username.length() + ":" + username + (tenantId == null ? ":platform" : ":tenant:" + tenantId);
    }

    public static String tenantKey(String tenantId) {
        return "perm:tenant-enabled:" + tenantId;
    }

    @Override
    public AuthorizationView view(String username, String tenantId) {
        if (!StringUtils.hasText(username)) {
            return null;
        }
        AuthorizationView direct =
                cache.guardedGet(key(username, tenantId), ttl, TYPE, () -> closureService.directView(username, tenantId));
        if (direct == null || !direct.requiresDelegation()) {
            return direct;
        }
        if (tenantId == null) {
            return null;
        }
        // Do not copy platform grants into every tenant cache. Revoking a role evicts only the base key.
        boolean enabled = cache.guardedGet(tenantKey(tenantId), ttl, new TypeReference<Boolean>() {},
                () -> closureService.enabledTenant(tenantId));
        return enabled ? AuthorizationView.delegated(view(username, null)) : null;
    }

    @Override
    public List<String> resolve(String username, String tenantId) {
        AuthorizationView current = view(username, tenantId);
        return current == null ? List.of() : current.permissions();
    }
}

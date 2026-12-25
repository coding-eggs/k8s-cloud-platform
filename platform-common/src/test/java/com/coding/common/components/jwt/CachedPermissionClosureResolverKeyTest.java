package com.coding.common.components.jwt;

import com.coding.common.components.cache.RedisJsonCache;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 缓存键是 platform-api 与 platform-gateway 之间的**契约**：两边各自注册一份解析器、共用同一个 Redis，
 * 键形状一变，两边就各算各的（改角色后网关与 api 看到的权限不一致）。故这里钉死完整字面量。
 */
class CachedPermissionClosureResolverKeyTest {

    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    ValueOperations<String, String> valueOps = mock(ValueOperations.class);
    PermissionClosureService closureService = mock(PermissionClosureService.class);
    CachedPermissionClosureResolver resolver = new CachedPermissionClosureResolver(
            closureService, new RedisJsonCache(redis, JsonMapper.builder().build()), Duration.ofSeconds(30));

    CachedPermissionClosureResolverKeyTest() {
        when(redis.opsForValue()).thenReturn(valueOps);
    }

    @Test
    void cacheKeysSeparateViewsAndLegacyEntries() {
        resolver.resolve("alice", "t1");
        resolver.resolve("alice", null);
        verify(valueOps).get("platform:cache:perm:view:5:alice:tenant:t1");
        verify(valueOps).get("platform:cache:perm:view:5:alice:platform");
        verify(valueOps).setIfAbsent(ArgumentMatchers.eq("platform:cache:perm:view:5:alice:platform"),
                ArgumentMatchers.startsWith("loading:"), ArgumentMatchers.eq(Duration.ofSeconds(30)));
    }

    @Test
    void cachedRoleAndPermissionsAreOneSnapshot() {
        when(valueOps.get(anyString())).thenReturn("{\"requiresDelegation\":false,\"platformRoles\":[\"admin\"],\"permissions\":[\"a:b\"]}");
        assertThat(resolver.view("alice", null)).isEqualTo(new AuthorizationView(List.of("admin"), List.of("a:b")));
        verify(valueOps, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    void failedLoadCannotGrantOrCachePermissions() {
        when(closureService.directView(anyString(), any())).thenThrow(new IllegalStateException("db down"));
        Assertions.assertThatThrownBy(() -> resolver.resolve("alice", "t1"))
                .isInstanceOf(IllegalStateException.class);
        verify(valueOps, never()).set(anyString(), anyString(), any(Duration.class));
    }
}

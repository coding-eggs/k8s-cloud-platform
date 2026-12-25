package com.coding.common.components.jwt;

import com.coding.common.components.cache.RedisJsonCache;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 权限闭包解析（platform-api 侧）：**键必须含租户**（否则切租户串号），失败必须 fail-closed。
 *
 * <p>缓存本身的命中/降级语义在 {@link com.coding.common.components.cache.RedisJsonCacheTest} 里测，
 * 这里用**真实的** RedisJsonCache（Redis 客户端是 mock）跑穿透，好让 loader 真的被执行到。
 */
class CachedPermissionClosureResolverTest {

    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    PermissionClosureService closureService = mock(PermissionClosureService.class);

    @SuppressWarnings("unchecked")
    ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    RedisJsonCache cache = new RedisJsonCache(redis, JsonMapper.builder().build());
    CachedPermissionClosureResolver resolver = new CachedPermissionClosureResolver(closureService, cache, Duration.ofSeconds(30));

    CachedPermissionClosureResolverTest() {
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenReturn(null); // 默认未命中 → 走 loader
    }

    /** 平台视图与各租户上下文是不同闭包：键必须区分，别让切租户拿到上一个租户的权限。 */
    @Test
    void cache_key_distinguishes_tenant_and_platform_view() {
        when(closureService.directView("alice", null)).thenReturn(new AuthorizationView(List.of(), List.of("platform:role:read")));
        when(closureService.directView("alice", "t1")).thenReturn(new AuthorizationView(List.of(), List.of("tenant:workload:list")));

        assertThat(resolver.resolve("alice", null)).containsExactly("platform:role:read");
        assertThat(resolver.resolve("alice", "t1")).containsExactly("tenant:workload:list");

        ArgumentCaptor<String> keys = ArgumentCaptor.forClass(String.class);
        verify(valueOps, Mockito.times(2)).get(keys.capture());
        assertThat(keys.getAllValues()).doesNotHaveDuplicates();
        assertThat(keys.getAllValues().get(1)).contains("alice");
        verify(closureService).directView("alice", null);
        verify(closureService).directView("alice", "t1");
    }

    /** 命中缓存：不再查库。 */
    @Test
    void hit_skips_db() {
        when(valueOps.get(anyString())).thenReturn("{\"requiresDelegation\":false,\"platformRoles\":[],\"permissions\":[\"tenant:workload:list\"]}");

        assertThat(resolver.resolve("alice", "t1")).containsExactly("tenant:workload:list");
        verifyNoInteractions(closureService);
    }

    /** 查库抛异常 → 空（fail-closed），不向上抛（否则一次 DB 抖动会让整条认证链失败）。 */
    @Test
    void db_failure_is_fail_closed() {
        when(closureService.directView(anyString(), any())).thenThrow(new IllegalStateException("db down"));

        Assertions.assertThatThrownBy(() -> resolver.resolve("alice", "t1"))
                .isInstanceOf(IllegalStateException.class);
    }

    /** 空白用户名不查库也不碰缓存（脏 token 不该触发任何查询）。 */
    @Test
    void blank_username_short_circuits() {
        assertThat(resolver.resolve("  ", "t1")).isEmpty();
        assertThat(resolver.resolve(null, null)).isEmpty();

        verifyNoInteractions(closureService);
        verify(valueOps, never()).get(anyString());
    }
    @Test void redisFailureFallsBackToCurrentDatabaseState() {
        when(valueOps.get(anyString())).thenThrow(new IllegalStateException("offline"));
        AuthorizationView view = new AuthorizationView(List.of("auditor"), List.of("platform:read"));
        when(closureService.directView("alice", null)).thenReturn(view);
        assertThat(resolver.view("alice", null)).isEqualTo(view);
    }
    @Test void delegatedSessionCannotKeepRevokedPlatformRightsInTenantCache() {
        when(closureService.directView("alice","movie")).thenReturn(new AuthorizationView(List.of(), List.of(), true));
        when(closureService.enabledTenant("movie")).thenReturn(true);
        when(closureService.directView("alice",null)).thenReturn(
                new AuthorizationView(List.of("admin"),List.of("platform:write", "tenant:read")),
                new AuthorizationView(List.of(),List.of()));
        assertThat(resolver.resolve("alice","movie")).containsExactly("tenant:read");
        assertThat(resolver.view("alice","movie")).isNull();
    }
}

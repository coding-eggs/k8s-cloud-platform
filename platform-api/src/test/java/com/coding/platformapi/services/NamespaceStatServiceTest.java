package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.security.AuthContext;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sNamespaceStatClient;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link NamespaceStatService}：ns 键的唯一读写入口 —— 缓存优先、未命中采样、过旧补采。
 *
 * <p>用**真实** {@link RedisJsonCache}（配 mock 的 template），而不是 mock 缓存本身：阈值逻辑挂在校验
 * "取回来的 sampledAt 与最新一条差多少"，mock 掉缓存就把被测逻辑架空了。
 *
 * <p>另一组是**端点选择**：tenantId 为空走平台模式、非空走租户轨 —— 这条正是"平台侧消费者拿不到单 ns 行"
 * 那个缺口（C1/I1）的回归网：没有它，平台侧传 null 会一路打到 TENANT 边界被拒。
 */
class NamespaceStatServiceTest {

    private static final TypeReference<NamespaceSnapshotDTO> TYPE = new TypeReference<>() {};

    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    ValueOperations<String, String> valueOps = mock(ValueOperations.class);
    K8sNamespaceStatClient client = mock(K8sNamespaceStatClient.class);
    AuthContext auth = mock(AuthContext.class);
    RedisJsonCache cache;   // 真实实例，配 mock 的 template（与 RedisJsonCacheTest 同法）
    NamespaceStatService svc;

    NamespaceStatServiceTest() {
        when(redis.opsForValue()).thenReturn(valueOps);
        cache = new RedisJsonCache(redis, JsonMapper.builder().build());
        svc = new NamespaceStatService(cache, client, auth);
    }

    /** platform-api **不依赖 k8s-core**，夹具就地构造（不要引 k8s-core 的类） */
    private NamespaceSnapshotDTO snap(String ns, long sampledAt) {
        NamespaceSnapshotDTO s = new NamespaceSnapshotDTO();
        NamespaceStatDTO stat = new NamespaceStatDTO();
        stat.setNamespace(ns);
        s.setStat(stat);
        s.setAbnormalPodReasonCounts(new LinkedHashMap<>());
        s.setAbnormalPods(List.of());
        s.setUnhealthyWorkloads(List.of());
        s.setSampledAt(sampledAt);
        return s;
    }

    /** 把快照序列化成缓存里的值（与 RedisJsonCache 写入同一形态）。 */
    private static String json(NamespaceSnapshotDTO s) {
        return JsonMapper.builder().build().writeValueAsString(s);
    }

    @Test
    void newAllocationCannotReceiveOldNamespaceCache() {
        when(valueOps.get("platform:cache:ns:c1:shared")).thenReturn(json(snap("shared", 4L)));
        when(valueOps.get("platform:cache:ns-allocation:former")).thenReturn(json(snap("shared", 5L)));
        when(client.row("tenant-new", "c1", "shared")).thenReturn(snap("shared", 10L));

        assertThat(svc.rowForAllocation("replacement", "tenant-new", "c1", "shared").getSampledAt()).isEqualTo(10L);
        verify(client).row("tenant-new", "c1", "shared");
    }

    @Test
    void expansionReviewCannotSeedTenantUsageWithAdminData() {
        when(client.platformRow("c1", "shared")).thenReturn(snap("shared", 1L));
        when(client.row("t1", "c1", "shared")).thenReturn(snap("shared", 2L));
        svc.rowForAllocation("a", null, "c1", "shared");
        svc.rowForAllocation("a", "t1", "c1", "shared");
        verify(valueOps).get("platform:cache:ns-allocation:platform:a");
        verify(valueOps).get("platform:cache:ns-allocation:tenant:t1:a");
    }

    @Test
    void tenantSamplesAreIsolatedFromPlatformDelegationAndReallocation() {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setNamespace("shared");
        row.setId("old");
        row.setRoleTemplateId("tpl");
        // 平台管理员切入租户后，即使身份仍携带平台角色，也必须读取租户专属缓存。
        when(auth.isPlatformSide()).thenReturn(true);
        when(auth.hatTenantId()).thenReturn(null, "t1", "t1");
        when(client.row("t1", "c1", "shared")).thenReturn(snap("shared", 1L));

        svc.rowsForAllocations("t1", "c1", List.of(row));
        svc.rowsForAllocations("t1", "c1", List.of(row));
        row.setId("new");
        svc.rowsForAllocations("t1", "c1", List.of(row));

        verify(valueOps).multiGet(List.of("platform:cache:ns-overview:delegate:t1:c1:old:tpl"));
        verify(valueOps).multiGet(List.of("platform:cache:ns-overview:tenant:t1:c1:old:tpl"));
        verify(valueOps).multiGet(List.of("platform:cache:ns-overview:tenant:t1:c1:new:tpl"));
    }

    @Test
    void timeoutSkipsFurtherRequestsButKeepsFreshCacheHits() {
        List<PlatformTenantNamespace> rows = List.of("a", "b", "c").stream().map(ns -> {
            PlatformTenantNamespace row = new PlatformTenantNamespace();
            row.setNamespace(ns);
            row.setId(ns);
            return row;
        }).toList();
        when(valueOps.multiGet(any())).thenReturn(Arrays.asList(null, null, json(snap("c", 10L))));
        when(client.row("t1", "c1", "a")).thenThrow(new RuntimeException("Read timed out"));
        NamespaceStatService.Batch batch = svc.rowsForAllocations("t1", "c1", rows);

        assertThat(batch.rows()).extracting(s -> s.getStat().getNamespace()).containsExactly("c");
        assertThat(batch.errors()).containsOnlyKeys("a", "b");
        verify(client, never()).row("t1", "c1", "b");
        verify(client, never()).row("t1", "c1", "c");
    }

    // ==================== 端点选择：平台模式 vs 租户轨 ====================

    /** tenantId == null ⇒ 平台模式：调 client.platformRow（POST /namespacestats/platform/get），绝不碰租户端点。 */
    @Test
    void null_tenant_uses_platform_mode_sampler() {
        when(valueOps.get("platform:cache:ns:c1:team-a")).thenReturn(null);
        when(client.platformRow("c1", "team-a")).thenReturn(snap("team-a", 1_000L));

        assertThat(svc.row(null, "c1", "team-a").getStat().getNamespace()).isEqualTo("team-a");
        verify(client).platformRow("c1", "team-a");
        verify(client, never()).row(any(), anyString(), anyString());
    }

    /** tenantId != null ⇒ 租户轨：调 client.row（GET /namespacestats/{namespace}），绝不碰平台端点。 */
    @Test
    void tenant_scoped_uses_tenant_sampler() {
        long now = System.currentTimeMillis();
        when(valueOps.multiGet(any())).thenReturn(List.of(json(snap("a", now)), json(snap("b", now - 60_000))));
        when(client.row("t1", "c1", "b")).thenReturn(snap("b", now));

        svc.rows("t1", "c1", List.of("a", "b"));

        verify(client).row("t1", "c1", "b");
        verify(client, never()).platformRow(anyString(), anyString());
    }

    // ==================== 缓存优先 / 未命中采样 / 过旧补采（平台模式路径） ====================

    @Test
    void row_fills_from_sampler_on_miss_and_writes_back() {
        when(valueOps.get("platform:cache:ns:c1:team-a")).thenReturn(null);
        when(client.platformRow("c1", "team-a")).thenReturn(snap("team-a", 1_000L));

        assertThat(svc.row(null, "c1", "team-a").getStat().getNamespace()).isEqualTo("team-a");
        verify(valueOps).set(eq("platform:cache:ns:c1:team-a"), anyString(), eq(Duration.ofSeconds(45)));
    }

    @Test
    void rows_reuse_fresh_cached_rows_and_resample_only_stale_ones() {
        long now = System.currentTimeMillis();
        when(valueOps.multiGet(any())).thenReturn(List.of(
                json(snap("a", now)),          // 新鲜
                json(snap("b", now - 60_000))));  // 超过 15s 阈值 → 必须重采
        when(client.platformRow("c1", "b")).thenReturn(snap("b", now));

        List<NamespaceSnapshotDTO> out = svc.rows(null, "c1", List.of("a", "b"));

        assertThat(out).extracting(s -> s.getStat().getNamespace()).containsExactly("a", "b");
        verify(client, never()).platformRow(anyString(), eq("a"));
        verify(client).platformRow("c1", "b");
    }

    @Test
    void rows_with_no_skew_do_not_resample() {
        long now = System.currentTimeMillis();
        when(valueOps.multiGet(any())).thenReturn(List.of(json(snap("a", now)), json(snap("b", now - 5_000))));

        svc.rows(null, "c1", List.of("a", "b"));

        verify(client, never()).platformRow(anyString(), anyString());
    }

    /** 即使返回名称集合看似齐全，响应也必须与每次请求的缓存键一一对应。 */
    @Test
    void swappedPlatformSamplesCannotBeWrittenToAnotherNamespaceKey() {
        when(valueOps.multiGet(any())).thenReturn(Arrays.asList(null, null));
        when(client.platformRow("c1", "a")).thenReturn(snap("b", 1L));
        when(client.platformRow("c1", "b")).thenReturn(snap("a", 1L));
        assertThatThrownBy(() -> svc.rows(null, "c1", List.of("a", "b")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("命名空间");
        verify(client, never()).platformRow("c1", "b");
    }

    @Test
    void nullPlatformSampleCannotBeTreatedAsAnEmptyNamespace() {
        when(client.platformRow("c1", "a")).thenReturn(null);
        assertThatThrownBy(() -> svc.rows(null, "c1", List.of("a")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("命名空间");
    }

    @Test
    void wrongNamespaceInCachedRowAlsoFailsThePlatformBatch() {
        when(valueOps.multiGet(any())).thenReturn(List.of(json(snap("another", 1L))));
        assertThatThrownBy(() -> svc.rows(null, "c1", List.of("a")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("命名空间");
    }

    /** 租户页有显式缺数明细，保留可用行及按空间返回的错误。 */
    @Test
    void allocatedTenantBatchStillReportsTheInvalidRowIndividually() {
        PlatformTenantNamespace a = new PlatformTenantNamespace();
        a.setNamespace("a");
        a.setId("first");
        PlatformTenantNamespace b = new PlatformTenantNamespace();
        b.setNamespace("b");
        b.setId("second");
        when(client.row("t", "c1", "a")).thenReturn(snap("wrong", 1L));
        when(client.row("t", "c1", "b")).thenReturn(snap("b", 1L));
        NamespaceStatService.Batch batch = svc.rowsForAllocations("t", "c1", List.of(a, b));
        assertThat(batch.errors()).containsOnlyKeys("a");
        assertThat(batch.rows()).extracting(r -> r.getStat().getNamespace()).containsExactly("b");
    }

    /** 全未命中：每个 ns 都走采样器，输出按 ns 名排序（键批在 service 内排序，与传入顺序无关）。 */
    @Test
    void rows_sample_all_on_full_cache_miss_in_sorted_order() {
        when(valueOps.multiGet(any())).thenReturn(Arrays.asList(null, null));
        when(client.platformRow("c1", "a")).thenReturn(snap("a", 2L));
        when(client.platformRow("c1", "b")).thenReturn(snap("b", 1L));

        List<NamespaceSnapshotDTO> out = svc.rows(null, "c1", List.of("b", "a"));

        assertThat(out).extracting(s -> s.getStat().getNamespace()).containsExactly("a", "b");
        verify(client).platformRow("c1", "a");
        verify(client).platformRow("c1", "b");
    }
}

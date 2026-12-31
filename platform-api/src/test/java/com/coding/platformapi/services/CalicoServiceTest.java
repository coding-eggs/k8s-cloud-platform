package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.CalicoPolicyKind;
import com.coding.common.models.k8s.dto.CalicoPolicyResourceDTO;
import com.coding.common.models.k8s.dto.IpamBlockStatDTO;
import com.coding.common.models.k8s.dto.IpoolDTO;
import com.coding.common.models.k8s.dto.PoolIpamSummaryDTO;
import com.coding.common.components.cache.RedisJsonCache;
import com.coding.platformapi.k8s.K8sCalicoClient;
import com.coding.platformapi.models.ComponentFlagDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CalicoService 删除守卫 + IPAM 降级单测（mock K8sCalicoClient，不触网）。
 * <p>守卫铁律（spec §5.3）：allocated&gt;0 拒删；汇总不可用（null/异常）→ 无法确认占用 → 保守拒删。
 * <p>缓存用 {@link RedisJsonCache} 和内存模拟的 Redis 客户端，验证派生数据缓存和降级，
 * 缓存语义本身在 RedisJsonCacheTest 里测。
 */
class CalicoServiceTest {

    private final K8sCalicoClient k8s = mock(K8sCalicoClient.class);
    private final ClusterCapabilityService capabilities = mock(ClusterCapabilityService.class);
    private final CalicoService svc = new CalicoService(k8s, inMemoryCache(), mock(ComponentFeatureGuard.class), capabilities);

    @BeforeEach
    void calicoApis() {
        when(capabilities.groups("c1")).thenReturn(Map.of(
                "projectcalico.org", List.of("v3"), "crd.projectcalico.org", List.of("v1")));
    }

    @Test
    void v3WithoutIpamBlockStillSupportsPoolsAndRejectsIpamBeforeReadingCachedData() {
        IpoolDTO pool = new IpoolDTO();
        pool.setClusterId("c1");
        when(k8s.ipamSummary("c1", "pool")).thenReturn(summary(1));
        assertThat(svc.ipamSummary("c1", "pool")).isNotNull();

        when(capabilities.groups("c1")).thenReturn(Map.of("projectcalico.org", List.of("v3")));
        svc.createIppool(pool);
        verify(k8s).createIppool(pool);
        assertThatThrownBy(() -> svc.ipamSummary("c1", "pool"))
                .hasMessageContaining("crd.projectcalico.org/v1").hasMessageContaining("刷新集群能力");
        verify(k8s).ipamSummary("c1", "pool");
    }

    @Test
    void legacyCalicoApiSupportsPolicyButCannotProvidePoolsOrIpamAlone() {
        when(capabilities.groups("c1")).thenReturn(Map.of("crd.projectcalico.org", List.of("v1")));
        IpoolDTO pool = new IpoolDTO();
        pool.setClusterId("c1");
        assertThatThrownBy(() -> svc.createIppool(pool)).hasMessageContaining("projectcalico.org/v3");
        assertThatThrownBy(() -> svc.ipamSummary("c1", "pool")).hasMessageContaining("projectcalico.org/v3");
        CalicoPolicyResourceDTO policy = new CalicoPolicyResourceDTO();
        policy.setClusterId("c1");
        CalicoPolicyKind type = CalicoPolicyKind.GLOBAL_NETWORK_POLICY;
        svc.createPolicy(type, policy);
        verify(k8s).createPolicy(type, policy);
    }

    @Test
    void missingCalicoBlocksWritesAndCachedIpamButPermitsRelease() {
        ClusterComponentService components = mock(ClusterComponentService.class);
        ComponentFeatureGuard guard = new ComponentFeatureGuard(components);
        CalicoService guarded = new CalicoService(k8s, inMemoryCache(), guard, capabilities);
        IpoolDTO pool = new IpoolDTO();
        pool.setClusterId("c1");
        when(components.flags("c1")).thenReturn(Map.of("ipam", new ComponentFlagDTO(true, null, List.of())));
        when(k8s.ipamIsFree("c1", "10.0.0.8")).thenReturn(true);
        assertThat(guarded.ipamIsFree("c1", "10.0.0.8")).isTrue();

        ComponentFlagDTO missing = new ComponentFlagDTO(false, "缺少 Calico", List.of("Calico"));
        when(components.flags("c1")).thenReturn(Map.of("network", missing, "ipam", missing));
        assertThatThrownBy(() -> guarded.createIppool(pool)).hasMessageContaining("Calico");
        assertThatThrownBy(() -> guarded.updateIppool(pool)).hasMessageContaining("Calico");
        assertThatThrownBy(() -> guarded.ipamIsFree("c1", "10.0.0.8")).hasMessageContaining("Calico");
        verify(k8s, never()).createIppool(any());
        verify(k8s, never()).updateIppool(any());

        guarded.deleteIpreervation("c1", "old");
        verify(k8s).deleteIpreervation("c1", "old");
    }

    /** 真 {@link RedisJsonCache} + 内存假 Redis（get/set 落在一个 map 上）：既保留
     *  "命中缓存就不再打 k8s" 的断言（见 {@code ipamSummary_caches_success}），又不依赖真 Redis。
     *  缓存本身的降级语义在 RedisJsonCacheTest 里测。 */
    private static RedisJsonCache inMemoryCache() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        Map<String, String> store = new HashMap<>();
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(inv -> store.get(inv.getArgument(0, String.class)));
        doAnswer(inv -> store.put(inv.getArgument(0), inv.getArgument(1)))
                .when(ops).set(anyString(), anyString(), any(Duration.class));
        return new RedisJsonCache(redis, JsonMapper.builder().build());
    }

    private static PoolIpamSummaryDTO summary(long allocated) {
        PoolIpamSummaryDTO s = new PoolIpamSummaryDTO();
        s.setPoolName("p");
        s.setAllocated(allocated);
        return s;
    }

    @Test
    void delete_blocked_when_pool_has_allocated_ips() {
        when(k8s.ipamSummary(anyString(), anyString())).thenReturn(summary(42));
        assertThatThrownBy(() -> svc.deleteIppool("c1", "p"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("42");
        verify(k8s, never()).deleteIppool(anyString(), anyString());
    }

    @Test
    void delete_allowed_when_pool_empty() {
        when(k8s.ipamSummary(anyString(), anyString())).thenReturn(summary(0));
        svc.deleteIppool("c1", "p"); // 不抛错
        verify(k8s).deleteIppool("c1", "p");
    }

    @Test
    void delete_blocked_when_summary_unavailable_null() {
        // 汇总返回 null（源不可用）→ 无法确认占用 → 保守拒删，绝不放行
        when(k8s.ipamSummary(anyString(), anyString())).thenReturn(null);
        assertThatThrownBy(() -> svc.deleteIppool("c1", "p"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("无法确认");
        verify(k8s, never()).deleteIppool(anyString(), anyString());
    }

    @Test
    void delete_blocked_when_summary_throws() {
        // 汇总查询抛异常（集群断开 / capability 缺失）→ safe() 降级 null → 保守拒删
        when(k8s.ipamSummary(anyString(), anyString())).thenThrow(new RuntimeException("connection refused"));
        assertThatThrownBy(() -> svc.deleteIppool("c1", "p"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("无法确认");
        verify(k8s, never()).deleteIppool(anyString(), anyString());
    }

    @Test
    void ipamSummary_degrades_to_null_on_source_error() {
        // 派生查询降级（spec §9）：源不可用 → null（前端「—」），不抛错、不缓存失败
        when(k8s.ipamSummary(anyString(), anyString())).thenThrow(new RuntimeException("boom"));
        assertThat(svc.ipamSummary("c1", "p")).isNull();
    }

    @Test
    void ipamSummary_caches_success() {
        // 成功结果进 TTL 缓存：第二次调用不再触网
        when(k8s.ipamSummary(anyString(), anyString())).thenReturn(summary(3));
        assertThat(svc.ipamSummary("c1", "p").getAllocated()).isEqualTo(3L);
        assertThat(svc.ipamSummary("c1", "p").getAllocated()).isEqualTo(3L);
        verify(k8s, Mockito.times(1)).ipamSummary(anyString(), anyString());
    }

    /** 页面读到的空池快照仍在缓存时，删除必须回源，以最新的已分配数阻止删除。 */
    @Test
    void deleteRechecksLiveAllocationsEvenWhenCachedSummaryIsEmpty() {
        when(k8s.ipamSummary("c1", "p")).thenReturn(summary(0), summary(2));
        assertThat(svc.ipamSummary("c1", "p").getAllocated()).isZero();
        assertThat(svc.ipamSummary("c1", "p").getAllocated()).isZero();

        assertThatThrownBy(() -> svc.deleteIppool("c1", "p"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("2 个已分配 IP");
        verify(k8s, Mockito.times(2)).ipamSummary("c1", "p");
        verify(k8s, never()).deleteIppool(anyString(), anyString());
    }

    /** 块统计可复用缓存，但 IPAM 能力消失后不能通过缓存继续读取。 */
    @Test
    void blockStatsCheckCapabilitiesBeforeUsingTheCache() {
        IpamBlockStatDTO stat = new IpamBlockStatDTO();
        stat.setCidr("10.2.0.0/26");
        stat.setAllocated(2L);
        stat.setFree(62L);
        when(k8s.ipamBlocks("c1", "p", "n1")).thenReturn(List.of(stat));
        assertThat(svc.ipamBlocks("c1", "p", "n1")).containsExactly(stat);
        assertThat(svc.ipamBlocks("c1", "p", "n1")).containsExactly(stat);

        when(capabilities.groups("c1")).thenReturn(Map.of("projectcalico.org", List.of("v3")));
        assertThatThrownBy(() -> svc.ipamBlocks("c1", "p", "n1")).hasMessageContaining("crd.projectcalico.org/v1");
        verify(k8s).ipamBlocks("c1", "p", "n1");
    }

    @Test
    void createIppool_passthrough_to_client() {
        IpoolDTO dto = new IpoolDTO();
        dto.setClusterId("c1");
        dto.setName("p");
        when(k8s.createIppool(dto)).thenReturn(dto);
        assertThat(svc.createIppool(dto).getName()).isEqualTo("p");
        verify(k8s).createIppool(dto);
    }

}

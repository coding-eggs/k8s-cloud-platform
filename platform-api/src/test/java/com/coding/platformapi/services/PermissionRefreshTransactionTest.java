package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.components.jwt.CachedPermissionClosureResolver;
import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.TenantOverviewDTO;
import com.coding.data.mapper.auth.AuthorizationTargetMapper;
import com.coding.data.mapper.auth.AuthorizationTargetMapper.Target;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.controllers.PermissionController;
import com.coding.platformapi.models.PermissionKeyRequest;
import com.coding.platformapi.models.PermissionPointRequest;
import com.coding.platformapi.security.PermissionRegistryFactory;
import com.coding.platformapi.security.PermissionRuleNotifications;
import com.coding.platformapi.security.PermissionRuleReloader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 使用项目 Mapper 和 Spring 事务代理，区分写入失败、已提交但未刷新、其他实例漏收通知。 */
@ExtendWith(OutputCaptureExtension.class)
class PermissionRefreshTransactionTest {

    private static final String OVERVIEW = "/tenant/overview";
    private static final String DETAIL = OVERVIEW + "/breakdown";
    private static final String VIEW = "tenant:overview:view";
    private static final String ADMIN = "platform:allocation:list";
    private static final String API_CHANNEL = PermissionRegistry.RELOAD_CHANNEL + ":platform-api";
    private static final String PRIVATE_TEXT = "private-f01-diagnostic";

    @EnableTransactionManagement
    static class Transactions {}

    private final EmbeddedDatabase database = new EmbeddedDatabaseBuilder()
            .generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
    private final JdbcTemplate jdbc = new JdbcTemplate(database);
    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private final RedisJsonCache cache = mock();
    private final AuthorizationTargetMapper targets = mock();
    private final StringRedisTemplate redis = mock();
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final NamespaceStatService stats = mock();
    private PlatformPermissionMapper real;
    private PlatformPermissionMapper mapper;
    private PermissionRegistry local;
    private PermissionController controller;

    @BeforeEach
    void startApi() throws Exception {
        jdbc.execute("SET MODE MySQL");
        jdbc.execute("""
                create table platform_permission (id varchar(64) primary key, domain varchar(24),
                    service varchar(32), resource varchar(128), action varchar(12), code varchar(128),
                    description varchar(128), created_at timestamp, deleted_at timestamp)
                """);
        add("overview", OVERVIEW, VIEW);
        add("overview-admin", OVERVIEW, ADMIN);
        add("detail", DETAIL, VIEW);
        add("detail-admin", DETAIL, ADMIN);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(database);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformPermissionMapper.xml"));
        real = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformPermissionMapper.class);
        mapper = mock(PlatformPermissionMapper.class, delegatesTo(real));

        RequestMappingHandlerMapping mappings = mock();
        when(mappings.getHandlerMethods()).thenReturn(Map.of(
                RequestMappingInfo.paths(OVERVIEW).methods(RequestMethod.POST).build(), mock(HandlerMethod.class),
                RequestMappingInfo.paths(DETAIL).methods(RequestMethod.POST).build(), mock(HandlerMethod.class)));
        when(targets.holders(null, "detail")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return List.of(new Target("alice", "t1"));
        });
        when(redis.convertAndSend(anyString(), anyString())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return 1L;
        });

        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(database));
        context.registerBean(PlatformPermissionMapper.class, () -> mapper);
        context.registerBean(RequestMappingHandlerMapping.class, () -> mappings);
        context.registerBean(AuthorizationTargetMapper.class, () -> targets);
        context.registerBean(RedisJsonCache.class, () -> cache);
        context.registerBean(StringRedisTemplate.class, () -> redis);
        ReactiveStringRedisTemplate subscriber = mock();
        doReturn(Flux.never()).when(subscriber).listenToChannel(API_CHANNEL);
        context.registerBean(ReactiveStringRedisTemplate.class, () -> subscriber);
        context.registerBean(PlatformTenantNamespaceMapper.class, () -> allocations);
        context.registerBean(NamespaceStatService.class, () -> stats);
        context.register(Transactions.class, PermissionController.class, PermissionService.class,
                PermissionRowWriter.class, AuthorizationInvalidation.class, PermissionRegistryFactory.class,
                PermissionRuleReloader.class, PermissionRuleNotifications.class, TenantOverviewService.class,
                NamespaceProtectionProperties.class);
        context.refresh();
        controller = context.getBean(PermissionController.class);
        local = context.getBean(PermissionRegistry.class);
        clearInvocations(mapper, cache, redis);
    }

    @AfterEach
    void shutdown() {
        context.close();
        database.shutdown();
    }

    private void add(String id, String path, String code) {
        jdbc.update("""
                insert into platform_permission(id,domain,service,resource,action,code)
                values(?,'API','platform-api',?,'POST',?)
                """, id, path, code);
    }

    private static PermissionKeyRequest key() {
        PermissionKeyRequest key = new PermissionKeyRequest();
        key.setId("detail");
        return key;
    }

    private static PermissionPointRequest change() {
        PermissionPointRequest request = new PermissionPointRequest();
        request.setId("detail");
        request.setDomain("API");
        request.setResource(DETAIL);
        request.setAction("POST");
        request.setCode("tenant:overview:custom");
        return request;
    }

    private Set<String> detailCodes() {
        return local.requiredCodes(PlatformServices.API, "POST", DETAIL).orElseThrow();
    }

    /** 写前校验、事务内反查持有人任一步失败都不能变成“已提交，等待刷新”。 */
    @ParameterizedTest
    @ValueSource(strings = {"validation", "transaction"})
    void failureBeforeCommitDoesNotEvictOrPublish(String stage) {
        IllegalStateException failure = new IllegalStateException(stage);
        if ("validation".equals(stage)) {
            doThrow(failure).when(mapper).selectAllActive();
        } else {
            doThrow(failure).when(targets).holders(null, "detail");
        }
        assertThatThrownBy(() -> controller.delete(key())).isSameAs(failure);
        assertThat(real.selectByPrimaryKey("detail")).isNotNull();
        assertThat(detailCodes()).containsExactlyInAnyOrder(VIEW, ADMIN);
        verifyNoInteractions(redis, cache);
    }

    /** 保留写事务中反查持有人、提交后失效缓存、随后刷新并通知的执行顺序。 */
    @Test
    void deleteEvictsOnceBeforeReloadAndDoesNotRepeatOnResubmission() {
        assertThat(controller.delete(key()).getData().name()).isEqualTo("NOTIFIED");
        InOrder order = inOrder(mapper, targets, cache, redis);
        order.verify(mapper).selectAllActive();
        order.verify(mapper).softDeleteById("detail");
        order.verify(targets).holders(null, "detail");
        order.verify(cache).evict(List.of(CachedPermissionClosureResolver.key("alice", "t1")));
        order.verify(mapper).selectAllActive();
        order.verify(redis).convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
        order.verify(redis).convertAndSend(eq(API_CHANNEL), anyString());

        assertThatThrownBy(() -> controller.delete(key())).isInstanceOfSatisfying(CloudPlatformException.class,
                error -> assertThat(error.getCode()).isEqualTo(10027));
        verify(mapper).softDeleteById("detail");
        verify(cache).evict(List.of(CachedPermissionClosureResolver.key("alice", "t1")));
        verify(redis, times(2)).convertAndSend(anyString(), anyString());
    }

    /** 授权视图失效有独立的延迟重试，不应重新写库或重复广播。 */
    @Test
    void cacheRetryDoesNotRepeatPermissionWritesOrSignals(CapturedOutput output) {
        List<String> keys = List.of(CachedPermissionClosureResolver.key("alice", "t1"));
        doThrow(new IllegalStateException(PRIVATE_TEXT)).doNothing().when(cache).evict(keys);
        assertThat(controller.delete(key()).getData().name()).isEqualTo("NOTIFIED");
        await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> verify(cache, times(2)).evict(keys));
        verify(mapper).softDeleteById("detail");
        verify(redis).convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
        verify(redis).convertAndSend(eq(API_CHANNEL), anyString());
        assertThat(output.getAll()).doesNotContain(PRIVATE_TEXT);
    }

    /** 写前校验通过后若读到不完整快照，不得替换本地表，也不能漏掉已提交变更的广播。 */
    @Test
    void rejectedPostCommitSnapshotKeepsLastGoodRulesAndStillSignals() {
        doReturn(real.selectAllActive()).doReturn(List.of()).when(mapper).selectAllActive();
        assertThat(controller.delete(key()).getData().name()).isEqualTo("PENDING");
        assertThat(real.selectByPrimaryKey("detail")).isNull();
        assertThat(detailCodes()).containsExactlyInAnyOrder(VIEW, ADMIN);
        verify(redis).convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
        verify(redis).convertAndSend(eq(API_CHANNEL), anyString());
    }

    /** 写事务已提交时，重读失败也必须通知两个频道，并让调用方知道无需重提写操作。 */
    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "delete"})
    void committedChangeSurvivesLocalReadFailure(String operation, CapturedOutput output) {
        doReturn(real.selectAllActive()).doThrow(new IllegalStateException(PRIVATE_TEXT)).when(mapper).selectAllActive();
        PermissionPointRequest request = change();
        String result = switch (operation) {
            case "create" -> {
                JsonNode created = JsonMapper.builder().build().valueToTree(controller.create(request).getData());
                assertThat(real.selectByPrimaryKey(created.path("id").asString()).getCode()).isEqualTo(request.getCode());
                verifyNoInteractions(cache);
                yield created.path("refresh").asString();
            }
            case "update" -> {
                String state = controller.update(request).getData().name();
                assertThat(real.selectByPrimaryKey("detail").getCode()).isEqualTo(request.getCode());
                yield state;
            }
            default -> {
                String state = controller.delete(key()).getData().name();
                assertThat(real.selectByPrimaryKey("detail")).isNull();
                yield state;
            }
        };
        if (!"create".equals(operation)) {
            verify(cache).evict(List.of(CachedPermissionClosureResolver.key("alice", "t1")));
        }
        assertThat(result).isEqualTo("PENDING");
        assertThat(detailCodes()).containsExactlyInAnyOrder(VIEW, ADMIN);
        verify(redis).convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
        verify(redis).convertAndSend(eq(API_CHANNEL), anyString());
        assertThat(output.getAll()).doesNotContain(PRIVATE_TEXT);
    }

    /** 手动重载必须安装校验过的同一份快照。 */
    @Test
    void manualReloadValidatesAndInstallsOneRead() {
        real.softDeleteById("detail");
        doReturn(real.selectAllActive()).doThrow(new IllegalStateException("unexpected second read"))
                .when(mapper).selectAllActive();
        assertThat(controller.reload().getData().name()).isEqualTo("NOTIFIED");
        assertThat(detailCodes()).containsExactly(ADMIN);
        verify(mapper).selectAllActive();
        verify(redis).convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
        verify(redis).convertAndSend(eq(API_CHANNEL), anyString());
    }

    /** 手动重载仍须拒绝裸端点，不向其他实例传播未通过校验的快照。 */
    @Test
    void manualReloadRejectsUncoveredEndpoints() {
        real.softDeleteById("detail");
        real.softDeleteById("detail-admin");
        assertThatThrownBy(controller::reload).isInstanceOfSatisfying(CloudPlatformException.class,
                error -> assertThat(error.getCode()).isEqualTo(10031));
        assertThat(detailCodes()).containsExactlyInAnyOrder(VIEW, ADMIN);
        verifyNoInteractions(redis, cache);
    }

    /** 手动重载未写库，读失败仍向调用方报错，不能假报已更新本地。 */
    @Test
    void manualReadFailureIsNotACommittedChange() {
        IllegalStateException failure = new IllegalStateException("offline");
        doThrow(failure).when(mapper).selectAllActive();
        assertThatThrownBy(controller::reload).isSameAs(failure);
        assertThat(detailCodes()).containsExactlyInAnyOrder(VIEW, ADMIN);
        verifyNoInteractions(redis, cache);
    }

    /** 一个频道投递失败不影响另一个，API 订阅者数量不能当作网关收到了通知。 */
    @ParameterizedTest
    @ValueSource(strings = {PermissionRegistry.RELOAD_CHANNEL, API_CHANNEL})
    void channelFailuresAreIndependent(String channel, CapturedOutput output) {
        doThrow(new IllegalStateException(PRIVATE_TEXT)).doReturn(0L).doReturn(null)
                .when(redis).convertAndSend(eq(channel), anyString());
        assertThat(controller.delete(key()).getData().name()).isEqualTo("PENDING");
        assertThat(real.selectByPrimaryKey("detail")).isNull();
        assertThat(detailCodes()).containsExactly(ADMIN);
        assertThat(controller.reload().getData().name()).isEqualTo("PENDING");
        assertThat(controller.reload().getData().name()).isEqualTo("PENDING");
        verify(redis, times(3)).convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
        verify(redis, times(3)).convertAndSend(eq(API_CHANNEL), anyString());
        assertThat(output.getAll()).doesNotContain(PRIVATE_TEXT);
    }

    /** 仅从 API 域移出和移入时刷新 URL 规则。非 API 变更仍然清理授权视图。 */
    @Test
    void movingAcrossDomainsRefreshesBothWaysAndKeepsInvalidation() {
        PermissionPointRequest request = change();
        request.setDomain("Page");
        request.setAction("view");
        assertThat(controller.update(request).getData().name()).isEqualTo("NOTIFIED");
        assertThat(detailCodes()).containsExactly(ADMIN);
        request.setDomain("K8S");
        request.setAction("POST");
        assertThat(controller.update(request).getData().name()).isEqualTo("NOT_REQUIRED");
        assertThat(controller.update(change()).getData().name()).isEqualTo("NOTIFIED");
        assertThat(detailCodes()).containsExactlyInAnyOrder(ADMIN, request.getCode());
        verify(cache, times(3)).evict(List.of(CachedPermissionClosureResolver.key("alice", "t1")));
        verify(redis, times(2)).convertAndSend(PermissionRegistry.RELOAD_CHANNEL, "reload");
        verify(redis, times(2)).convertAndSend(eq(API_CHANNEL), anyString());
    }

    /** 其他域的新增和删除无需第二次读取 API 规则，不能因为这次读取失败而误报失败。 */
    @ParameterizedTest
    @ValueSource(strings = {"Page", "K8S"})
    void unrelatedDomainSkipsReloadAndBothChannels(String domain) {
        PermissionPointRequest request = change();
        request.setDomain(domain);
        request.setAction("Page".equals(domain) ? "view" : "GET");
        JsonNode created = JsonMapper.builder().build().valueToTree(controller.create(request).getData());
        assertThat(created.path("refresh").asString()).isEqualTo("NOT_REQUIRED");
        PermissionKeyRequest key = new PermissionKeyRequest();
        key.setId(created.path("id").asString());
        assertThat(controller.delete(key).getData().name()).isEqualTo("NOT_REQUIRED");
        verify(mapper, times(2)).selectAllActive();
        verifyNoInteractions(redis);
    }

    /** 模拟其他实例收紧明细权限而本实例没有收到广播，旧规则不能继续夹带命名空间明细。 */
    @Test
    void overviewOmitsDetailsBeforeLocalRulesCatchUp() {
        TenantOverviewService service = tenantWithOneNamespace();
        assertThat(service.overview("t1").getBreakdown()).hasSize(1);
        real.softDeleteById("detail");
        assertThat(detailCodes()).containsExactlyInAnyOrder(VIEW, ADMIN);
        TenantOverviewDTO result = service.overview("t1");
        assertThat(result.getTotal().getPodCount()).isEqualTo(2);
        assertThat(result.getBreakdown()).isNull();
        assertThat(service.breakdown("t1")).hasSize(1);
    }

    /** 无法核实最新规则时只省略可选明细，已有概览统计继续返回。 */
    @Test
    void failedRuleReadKeepsOverviewTotalsWithoutDetails(CapturedOutput output) {
        TenantOverviewService service = tenantWithOneNamespace();
        doThrow(new IllegalStateException(PRIVATE_TEXT)).when(mapper).selectAllActive();
        TenantOverviewDTO result = service.overview("t1");
        assertThat(result.getTotal().getPodCount()).isEqualTo(2);
        assertThat(result.getBreakdown()).isNull();
        assertThat(output.getAll()).doesNotContain(PRIVATE_TEXT);
    }

    /** 两个端点同时收紧时，即使各自快照内相等，也不能复用变更前放行的概览请求。 */
    @Test
    void equallyTightenedRulesMustMatchTheLocalSnapshotToo() {
        TenantOverviewService service = tenantWithOneNamespace();
        real.softDeleteById("detail");
        real.softDeleteById("overview");
        assertThat(service.overview("t1").getBreakdown()).isNull();
        controller.reload();
        assertThat(service.overview("t1").getBreakdown()).hasSize(1);
    }

    /** 反查采用运行时服务、HTTP 方法与 Ant 路径语义，不能仅按字面路径查明细。 */
    @Test
    void overviewUsesRuntimeMatchingForCurrentRules() {
        TenantOverviewService service = tenantWithOneNamespace();
        add("foreign", DETAIL, "platform:other");
        jdbc.update("update platform_permission set service='platform-auth' where id='foreign'");
        add("method-star", DETAIL, "platform:all");
        jdbc.update("update platform_permission set action='*' where id='method-star'");
        assertThat(service.overview("t1").getBreakdown()).hasSize(1);
        add("ant", OVERVIEW + "/*", "tenant:other");
        jdbc.update("update platform_permission set service='', action='post' where id='ant'");
        assertThat(service.overview("t1").getBreakdown()).isNull();
    }

    private TenantOverviewService tenantWithOneNamespace() {
        PlatformTenantNamespace allocation = new PlatformTenantNamespace();
        allocation.setTenantId("t1");
        allocation.setClusterId("c1");
        allocation.setNamespace("team-a");
        when(allocations.listActiveByTenant("t1")).thenReturn(List.of(allocation));
        NamespaceSnapshotDTO snapshot = new NamespaceSnapshotDTO();
        NamespaceStatDTO stat = new NamespaceStatDTO();
        stat.setNamespace("team-a");
        stat.setPodCount(2);
        snapshot.setStat(stat);
        snapshot.setAbnormalPodReasonCounts(Map.of());
        snapshot.setAbnormalPods(List.of());
        snapshot.setUnhealthyWorkloads(List.of());
        when(stats.rowsForAllocations("t1", "c1", List.of(allocation)))
                .thenReturn(new NamespaceStatService.Batch(List.of(snapshot), Map.of()));
        return context.getBean(TenantOverviewService.class);
    }
}

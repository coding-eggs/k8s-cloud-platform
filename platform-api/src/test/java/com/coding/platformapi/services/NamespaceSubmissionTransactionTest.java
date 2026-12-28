package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.NamespaceRequest.GpuItem;
import com.coding.data.models.auth.NamespaceRequest.QuotaItem;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 用提交入口的 Spring 事务与实际申请、分配 Mapper 验证锁顺序、并发去重和落库内容。 */
class NamespaceSubmissionTransactionTest {
    private final AuthContext auth = mock();
    private final K8sLifecycleClient lifecycle = mock();
    private final K8sComponentClient gpu = mock();
    private Connection observer;
    private JdbcTemplate db;
    private JdbcTemplate committed;
    private TransactionTemplate caller;
    private NamespaceRequestService service;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=10000";
        DriverManagerDataSource source = new DriverManagerDataSource(url);
        // 保持内存库存活，另用独立连接探测当前事务是否持有集群行锁。
        observer = source.getConnection();
        observer.setAutoCommit(false);
        db = new JdbcTemplate(source);
        committed = new JdbcTemplate(new DriverManagerDataSource(url));
        db.execute("""
                CREATE TABLE k8s_cluster(cluster_id VARCHAR PRIMARY KEY, cluster_name VARCHAR,
                    enabled INT, deleted_at TIMESTAMP);
                INSERT INTO k8s_cluster VALUES ('c', '集群', 1, NULL);
                CREATE TABLE platform_tenant_namespace(
                    id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR, namespace VARCHAR,
                    role_template_id VARCHAR, create_time TIMESTAMP, expires_at BIGINT, namespace_uid VARCHAR,
                    lifecycle VARCHAR, lifecycle_error VARCHAR);
                INSERT INTO platform_tenant_namespace(id,tenant_id,cluster_id,namespace,expires_at,namespace_uid,lifecycle)
                    VALUES ('space','t','c','allocated',4102444800000,'uid','ACTIVE');
                CREATE TABLE platform_namespace_request(
                    id VARCHAR PRIMARY KEY, tenant_id VARCHAR, applicant VARCHAR, kind VARCHAR, allocation_id VARCHAR,
                    namespace VARCHAR, cluster_id VARCHAR, purpose VARCHAR, expires_at BIGINT, quota_key VARCHAR,
                    baseline DECIMAL(36,9), target_value DECIMAL(36,9), approved_value DECIMAL(36,9),
                    reviewer VARCHAR, reason VARCHAR, status VARCHAR DEFAULT 'PENDING',
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, quota_items_json VARCHAR, gpu_items_json VARCHAR,
                    gpu_namespace_uid VARCHAR, reviewed_at TIMESTAMP, execution_error VARCHAR, executor VARCHAR,
                    source_request_id VARCHAR, previous_expires_at BIGINT, execution_attempt INT DEFAULT 0);
                """);
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/NamespaceRequestMapper.xml"),
                new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());

        when(auth.hatTenantId()).thenReturn("t");
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("alice").build());
        when(lifecycle.namespaceNameAvailable(eq("c"), anyString())).thenReturn(true);
        DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        caller = new TransactionTemplate(manager);
        NamespaceRequestService target = new NamespaceRequestService(auth, session.getMapper(NamespaceRequestMapper.class),
                session.getMapper(PlatformTenantNamespaceMapper.class), null, mock(NamespaceService.class),
                lifecycle, caller, new NamespaceGpuRequests(gpu));
        // 直接调用代理，避免用测试的外层事务掩盖 submit 上事务注解失效的情况。
        TransactionInterceptor interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.addAdvice(interceptor);
        service = (NamespaceRequestService) proxy.getProxy();
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        observer.close();
    }

    private NamespaceRequest form(String kind, String name) {
        NamespaceRequest request = new NamespaceRequest();
        request.setId("client-submit-01");
        request.setPurpose("首次提交");
        request.setKind(kind);
        request.setNamespace(name);
        request.setClusterId("c");
        request.setAllocationId("space");
        return request;
    }

    private int committedCount() {
        return committed.queryForObject("SELECT COUNT(*) FROM platform_namespace_request", Integer.class);
    }

    /** 独立事务只尝试取得锁，成功或失败均立即释放。 */
    private void probeClusterLock() throws SQLException {
        try (Statement statement = observer.createStatement()) {
            statement.executeQuery("SELECT cluster_id FROM k8s_cluster WHERE cluster_id='c' FOR UPDATE NOWAIT").close();
        } finally {
            observer.rollback();
        }
    }

    private GpuRequestOptions gpuOptions(String uid) {
        return new GpuRequestOptions(uid, 3, "EFFECTIVE", List.of(new GpuRequestOptions.Option(
                "gpu", "A100", 80L, "gpu.example/cards", "DRA", null, null, null, 8L)));
    }

    private GpuItem gpuItem() {
        return new GpuItem("gpu", BigDecimal.TWO, null, "表单型号", 1L, null, null, null, null, null);
    }

    /** 远程查询时不持有集群锁，写入申请后仍持有该锁直到提交。 */
    @Test
    void gpuOpenQueriesBeforeTakingClusterLockAndStoresServerSnapshot() throws SQLException {
        NamespaceRequest request = form("OPEN", "demo");
        request.setGpuItems(List.of(gpuItem()));
        request.setQuotaItems(List.of(new QuotaItem("pods", null, BigDecimal.TEN, BigDecimal.ONE)));
        when(lifecycle.namespaceNameAvailable("c", "demo")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            probeClusterLock();
            return true;
        });
        when(gpu.gpuOptions(new GpuNamespaceQuota.Query("c", null))).thenAnswer(call -> {
            probeClusterLock();
            return gpuOptions(null);
        });

        caller.executeWithoutResult(status -> {
            service.submit(request);
            assertThatThrownBy(this::probeClusterLock).isInstanceOf(SQLTimeoutException.class);
        });

        probeClusterLock();
        assertThat(committedCount()).isEqualTo(1);
        NamespaceRequest saved = service.mine().getFirst();
        assertThat(saved.getAllocationId()).isNull();
        assertThat(saved.getQuotaItems()).containsExactly(new QuotaItem("pods", null, BigDecimal.TEN, null));
        assertThat(saved.getGpuItems()).containsExactly(new GpuItem("gpu", BigDecimal.TWO, null,
                "A100", 80L, "gpu.example/cards", "DRA", null, null, 3L));
    }

    /** 一个空间等待 GPU 期间，同一集群另一个空间的申请必须可以提交。 */
    @Test
    void slowGpuDoesNotBlockAnotherOpeningAndClusterIsRechecked() throws Exception {
        NamespaceRequest slow = form("OPEN", "slow");
        slow.setGpuItems(List.of(gpuItem()));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        when(gpu.gpuOptions(any())).thenAnswer(call -> {
            started.countDown();
            assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            return gpuOptions(null);
        });
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> pending = workers.submit(() -> submitOutcome(slow));
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                NamespaceRequest other = form("OPEN", "another");
                other.setId("client-submit-02");
                assertThat(workers.submit(() -> submitOutcome(other)).get(3, TimeUnit.SECONDS)).isEqualTo("accepted");
                committed.update("UPDATE k8s_cluster SET enabled=0 WHERE cluster_id='c'");
            } finally {
                resume.countDown();
            }
            assertThat(pending.get(5, TimeUnit.SECONDS)).isEqualTo("目标集群不可用");
        }
        assertThat(committedCount()).isOne();
    }

    @Test
    void gpuFailureRollsBackCurrentTransactionAndReleasesClusterLock() throws SQLException {
        NamespaceRequest request = form("OPEN", "demo");
        request.setGpuItems(List.of(gpuItem()));
        IllegalStateException failure = new IllegalStateException("GPU 查询失败");
        when(gpu.gpuOptions(any())).thenAnswer(call -> {
            // 用同一数据源写入探针，确保异常时回滚的确是提交入口的事务。
            db.update("UPDATE k8s_cluster SET enabled=0 WHERE cluster_id='c'");
            throw failure;
        });

        assertThatThrownBy(() -> service.submit(request)).isSameAs(failure);
        assertThat(committed.queryForObject("SELECT enabled FROM k8s_cluster WHERE cluster_id='c'", Integer.class))
                .isEqualTo(1);
        assertThat(committedCount()).isZero();
        probeClusterLock();
    }

    @Test
    void submissionParticipatesInCallerRollback() {
        NamespaceRequest request = form("OPEN", "demo");
        caller.executeWithoutResult(status -> {
            service.submit(request);
            assertThat(db.queryForObject("SELECT COUNT(*) FROM platform_namespace_request", Integer.class)).isOne();
            assertThat(committedCount()).isZero();
            status.setRollbackOnly();
        });
        assertThat(committedCount()).isZero();
    }

    /** 首次响应丢失后，相同内容可重试，修改表单必须提示冲突。 */
    @Test
    void repeatedIdAcceptsOnlyTheSameSubmission() {
        NamespaceRequest first = form("OPEN", "demo");
        first.setTenantId("other");
        first.setApplicant("another");
        service.submit(first);
        service.submit(form("OPEN", "demo"));
        NamespaceRequest changed = form("OPEN", "demo");
        changed.setPurpose("重新编辑的用途");
        changed.setSourceRequestId("missing");
        assertThatThrownBy(() -> service.submit(changed)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("提交标识").hasMessageContaining("内容");

        assertThat(changed.getId()).isEqualTo(first.getId());
        assertThat(committedCount()).isOne();
        NamespaceRequest saved = service.mine().getFirst();
        assertThat(saved.getTenantId()).isEqualTo("t");
        assertThat(saved.getApplicant()).isEqualTo("alice");
        assertThat(saved.getPurpose()).isEqualTo("首次提交");
        assertThat(saved.getStatus()).isEqualTo("PENDING");
        verify(lifecycle).namespaceNameAvailable("c", "demo");
    }

    /** 只比较申请人可编辑的内容，忽略审批结果、服务端 GPU 快照、列表顺序和数字精度。 */
    @Test
    void quotaReplaysCompareOnlyUserControlledFields() {
        when(gpu.gpuOptions(any())).thenReturn(gpuOptions(null));
        NamespaceRequest first = form("OPEN", "demo");
        QuotaItem pods = new QuotaItem("pods", null, BigDecimal.TEN, null);
        QuotaItem cpu = new QuotaItem("limitsCpu", null, BigDecimal.ONE, null);
        first.setQuotaItems(List.of(cpu, pods));
        first.setGpuItems(List.of(gpuItem()));
        service.submit(first);
        committed.update("UPDATE platform_namespace_request SET status='PROVISIONING', allocation_id='new-space'");
        NamespaceRequest same = form("OPEN", "demo");
        same.setQuotaItems(List.of(pods, new QuotaItem("limitsCpu", null, new BigDecimal("1.00"), BigDecimal.TEN)));
        same.setGpuItems(List.of(gpuItem()));
        service.submit(same);
        NamespaceRequest changed = form("OPEN", "demo");
        changed.setQuotaItems(same.getQuotaItems());
        changed.setGpuItems(List.of(new GpuItem("gpu", BigDecimal.TEN, null, null, null, null, null, null, null, null)));
        assertThatThrownBy(() -> service.submit(changed)).hasMessageContaining("提交标识");
        NamespaceRequest different = form("OPEN", "demo");
        different.setQuotaItems(List.of(cpu));
        different.setGpuItems(List.of(gpuItem()));
        assertThatThrownBy(() -> service.submit(different)).hasMessageContaining("提交标识");
        verify(gpu).gpuOptions(any());
        verify(lifecycle).namespaceNameAvailable("c", "demo");
        assertThat(committedCount()).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"cluster", "name", "source", "kind", "expiry", "purpose"})
    void changingAnySubmittedFieldRequiresANewId(String field) {
        service.submit(form("OPEN", "demo"));
        NamespaceRequest changed = form("OPEN", "demo");
        switch (field) {
            case "cluster" -> changed.setClusterId("elsewhere");
            case "name" -> changed.setNamespace("other");
            case "source" -> changed.setSourceRequestId("previous");
            case "kind" -> changed.setKind("EXPAND");
            case "expiry" -> changed.setExpiresAt(4102444800000L);
            case "purpose" -> changed.setPurpose("修改用途");
            default -> throw new AssertionError(field);
        }
        assertThatThrownBy(() -> service.submit(changed)).hasMessageContaining("提交标识");
        assertThat(committedCount()).isOne();
    }

    @Test
    void sameClientIdIsIndependentAcrossTenantsAndApplicants() {
        service.submit(form("OPEN", "one"));
        when(auth.hatTenantId()).thenReturn("another");
        service.submit(form("OPEN", "two"));
        when(auth.current()).thenReturn(TokenUserInfo.builder().username("bob").build());
        service.submit(form("OPEN", "three"));
        assertThat(committedCount()).isEqualTo(3);
        assertThat(service.mine()).extracting(NamespaceRequest::getNamespace).containsExactly("three");
    }

    @Test
    void legacyExpansionUsesStoredAllocationAndDoesNotTakeApprovalFromClient() {
        NamespaceRequest request = form("EXPAND", "forged");
        request.setClusterId("forged");
        request.setQuotaKey("requestsCpu");
        request.setBaseline(BigDecimal.ONE);
        request.setTargetValue(new BigDecimal("1.125"));
        request.setApprovedValue(BigDecimal.TEN);

        service.submit(request);

        NamespaceRequest saved = service.mine().getFirst();
        assertThat(saved.getNamespace()).isEqualTo("allocated");
        assertThat(saved.getClusterId()).isEqualTo("c");
        assertThat(saved.getPreviousExpiresAt()).isEqualTo(4102444800000L);
        assertThat(saved.getQuotaItemsJson()).isNull();
        assertThat(saved.getQuotaKey()).isEqualTo("requestsCpu");
        assertThat(saved.getTargetValue()).isEqualByComparingTo("1.125");
        assertThat(saved.getApprovedValue()).isNull();
    }

    /** 续期表单可以提交空配额列表，原期限和空间归属必须来自分配记录。 */
    @Test
    void renewalRetainsEmptyListAndOriginalExpiry() {
        NamespaceRequest request = form("RENEW", "ignored");
        request.setPreviousExpiresAt(1L);
        request.setExpiresAt(4102444800001L);
        request.setQuotaItems(List.of());
        request.setGpuItems(List.of());

        service.submit(request);

        NamespaceRequest saved = service.mine().getFirst();
        assertThat(saved.getPreviousExpiresAt()).isEqualTo(4102444800000L);
        assertThat(saved.getExpiresAt()).isEqualTo(4102444800001L);
        assertThat(saved.getNamespace()).isEqualTo("allocated");
        assertThat(saved.getQuotaItems()).isEmpty();
        assertThat(saved.getGpuItems()).isNull();
    }

    /** 锁内发现同一开通和扩容插入撞键都必须比较内容，不能返回两次成功。 */
    @ParameterizedTest
    @ValueSource(strings = {"OPEN", "EXPAND"})
    void concurrentDifferentContentsKeepOnlyOneSubmission(String kind) throws Exception {
        CyclicBarrier read = new CyclicBarrier(2);
        when(gpu.gpuOptions(any())).thenAnswer(call -> {
            read.await(5, TimeUnit.SECONDS);
            return gpuOptions("EXPAND".equals(kind) ? "uid" : null);
        });
        NamespaceRequest first = form(kind, "demo");
        NamespaceRequest second = form(kind, "demo");
        first.setGpuItems(List.of(gpuItem()));
        second.setGpuItems(List.of(gpuItem()));
        second.setPurpose("内容不同");
        List<String> outcomes = submitTogether(first, second);
        assertThat(outcomes).containsOnlyOnce("accepted");
        assertThat(outcomes).anyMatch(message -> message.contains("提交标识"));
        assertThat(committedCount()).isOne();
    }

    /** 两次提交都经过首次查重后才放行。相同标识重放成功，不同标识抢同名空间只能接受一份。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void concurrentOpenChecksThePendingRequestUnderLock(boolean sameId) throws Exception {
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        when(lifecycle.namespaceNameAvailable("c", "demo")).thenAnswer(call -> {
            bothChecked.await(10, TimeUnit.SECONDS);
            return true;
        });
        NamespaceRequest first = form("OPEN", "demo");
        NamespaceRequest second = form("OPEN", "demo");
        if (!sameId) {
            second.setId("client-submit-02");
        }

        List<String> results = submitTogether(first, second);

        String secondResult = sameId ? "accepted" : "该名称已有分配或开通申请，请查看申请记录或更换名称";
        assertThat(results).containsExactlyInAnyOrder("accepted", secondResult);
        assertThat(committedCount()).isOne();
    }

    /** 扩容没有开通申请的集群锁。两个事务均已查重，插入冲突时必须重新锁定同一申请并核对归属。 */
    @Test
    void concurrentExpansionAcceptsDuplicateInsertButPersistsOnlyOnce() throws Exception {
        CyclicBarrier bothChecked = new CyclicBarrier(2);
        when(gpu.gpuOptions(new GpuNamespaceQuota.Query("c", "allocated"))).thenAnswer(call -> {
            bothChecked.await(10, TimeUnit.SECONDS);
            return gpuOptions("uid");
        });
        NamespaceRequest first = form("EXPAND", "ignored");
        NamespaceRequest second = form("EXPAND", "ignored");
        first.setGpuItems(List.of(gpuItem()));
        second.setGpuItems(List.of(gpuItem()));

        assertThat(submitTogether(first, second)).containsOnly("accepted");
        verify(gpu, times(2)).gpuOptions(new GpuNamespaceQuota.Query("c", "allocated"));
        assertThat(committedCount()).isOne();
        assertThat(service.mine().getFirst().getGpuItems().getFirst().namespaceUid()).isEqualTo("uid");
    }

    /** 只投递两个任务，同步点和读取结果都设置超时，不依赖休眠猜测事务先后。 */
    private List<String> submitTogether(NamespaceRequest first, NamespaceRequest second) throws Exception {
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> one = workers.submit(() -> submitOutcome(first));
            Future<String> two = workers.submit(() -> submitOutcome(second));
            return List.of(one.get(20, TimeUnit.SECONDS), two.get(20, TimeUnit.SECONDS));
        }
    }

    private String submitOutcome(NamespaceRequest request) {
        try {
            service.submit(request);
            return "accepted";
        } catch (IllegalArgumentException rejected) {
            return rejected.getMessage();
        }
    }
}

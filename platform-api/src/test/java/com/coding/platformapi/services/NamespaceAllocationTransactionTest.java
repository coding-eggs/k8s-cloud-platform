package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.AllocationCreateRequest;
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
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 用真实分配 Mapper 和 Spring 事务验证提交点、审批事务挂起及重试接替。集群操作使用替身。 */
class NamespaceAllocationTransactionTest {

    private final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    private final K8sClusterMapper clusters = mock(K8sClusterMapper.class);
    private final PlatformRbacTemplateMapper templates = mock(PlatformRbacTemplateMapper.class);
    private final K8sProvisioningService provisioning = mock(K8sProvisioningService.class);
    private final K8sLifecycleClient admin = mock(K8sLifecycleClient.class);
    private final NamespaceService namespaces = mock(NamespaceService.class);
    private final RegistryPullSecretService secrets = mock(RegistryPullSecretService.class);

    private Connection keeper;
    private JdbcTemplate db;
    private JdbcTemplate committed;
    private PlatformTenantNamespaceMapper allocations;
    private TransactionTemplate approval;
    private NamespaceAllocationService service;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=10000";
        DriverManagerDataSource source = new DriverManagerDataSource(url);
        // 每个事务独占连接，最后关闭保活连接即可释放这个用例的内存库。
        keeper = source.getConnection();
        db = new JdbcTemplate(source);
        // 通过另一数据源观察已提交的行，避免读到当前事务的写入或复用 MyBatis 会话缓存。
        committed = new JdbcTemplate(new DriverManagerDataSource(url));
        db.execute("""
                CREATE TABLE platform_tenant_namespace(
                    id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR, namespace VARCHAR,
                    role_template_id VARCHAR, create_time TIMESTAMP, expires_at BIGINT, namespace_uid VARCHAR,
                    lifecycle VARCHAR, lifecycle_error VARCHAR, lifecycle_attempt_at BIGINT,
                    UNIQUE (cluster_id, namespace));
                CREATE TABLE platform_namespace_request(id VARCHAR PRIMARY KEY);
                CREATE TABLE tx_marker(stage VARCHAR PRIMARY KEY);
                """);
        // 与 API 使用相同的下划线映射，确保加锁查询能读到本轮时间戳和 UID。
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"));
        allocations = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformTenantNamespaceMapper.class);

        DataSourceTransactionManager manager = new DataSourceTransactionManager(source);
        approval = new TransactionTemplate(manager);
        // 通过代理调用真实入口，让两个审批方法上的 NOT_SUPPORTED 参与测试。
        NamespaceAllocationService target = new NamespaceAllocationService(tenants, allocations, clusters, templates,
                provisioning, admin, namespaces, mock(AuthContext.class), secrets, manager);
        TransactionInterceptor interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.addAdvice(interceptor);
        service = (NamespaceAllocationService) proxy.getProxy();

        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("t1");
        tenant.setServiceAccount("dev");
        tenant.setStatus((byte) 1);
        when(tenants.selectByPrimaryKey("t1")).thenReturn(tenant);
        when(tenants.lockEnabled("t1")).thenReturn("t1");
        K8sCluster cluster = new K8sCluster();
        cluster.setEnabled(1);
        when(clusters.selectByPrimaryKey("c1")).thenReturn(cluster);
        PlatformRbacTemplate template = new PlatformRbacTemplate();
        template.setId("tpl");
        template.setName("ns-admin");
        template.setBuiltIn(1);
        when(templates.listAll()).thenReturn(List.of(template));
        when(templates.selectByPrimaryKey("tpl")).thenReturn(template);
        when(admin.namespaceUid("c1", "demo")).thenReturn("uid");
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        if (keeper != null) {
            keeper.close();
        }
    }

    private AllocationCreateRequest request() {
        AllocationCreateRequest req = new AllocationCreateRequest();
        req.setClusterId("c1");
        req.setNamespace("demo");
        req.setTenantId("t1");
        return req;
    }

    /** 手动接管的预览会逐表检查资源冲突，使用空表表示空间内没有其他平台资源。 */
    private void emptyNamespace() {
        db.execute("""
                CREATE TABLE platform_application(
                    cluster_id VARCHAR, namespace VARCHAR, name VARCHAR, deleted_at TIMESTAMP);
                CREATE TABLE platform_middleware_instance(
                    cluster_id VARCHAR, namespace VARCHAR, name VARCHAR, deleted_at TIMESTAMP);
                CREATE TABLE platform_pipeline(cluster_id VARCHAR, namespace VARCHAR, name VARCHAR);
                CREATE TABLE platform_ingress_port(cluster_id VARCHAR, namespace VARCHAR, port INT, status VARCHAR);
                CREATE TABLE platform_snapshot_plan(
                    cluster_id VARCHAR, namespace VARCHAR, pvc_name VARCHAR, platform_scope BOOLEAN);
                """);
    }

    /** 记录所在事务的实际提交或回滚，避免只凭调用次数判断事务是否独立。 */
    private void markTransaction(String stage) {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).as(stage).isTrue();
        db.update("INSERT INTO tx_marker(stage) VALUES (?)", stage);
    }

    /** 进入分配时已过期，即使前一步拿到了空间 UID 也要停止，不能再写配额、授权或删除现场。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiredAllocationStopsBeforeClusterWrites(boolean gpu) {
        AllocationCreateRequest request = request();
        request.setExpiresAt(System.currentTimeMillis() - 1);
        assertThatThrownBy(() -> {
            if (gpu) {
                service.createWithGpuQuota(request, "req", "uid", uid -> markTransaction("quota"));
            } else {
                service.createForRequest(request, "req");
            }
        }).isInstanceOf(CloudPlatformException.class).hasMessageContaining("截止时间");

        assertThat(allocations.selectByPrimaryKey("req")).isNull();
        assertThat(committed.queryForList("SELECT stage FROM tx_marker")).isEmpty();
        verifyNoInteractions(admin, provisioning, namespaces, secrets);
    }

    /** 两种审批都要挂起外层事务。审批随后回滚时，已完成的分配仍可由同一申请继续使用。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void allocationSurvivesRollbackOfTheCallingApproval(boolean gpu) {
        when(admin.ensureRequestedNamespace("c1", "demo", "req", gpu ? "uid" : null)).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return "uid";
        });
        doAnswer(call -> {
            markTransaction("insert");
            assertThat(allocations.selectByPrimaryKey("req")).isNull();
            return null;
        }).when(admin).checkCaStorage("c1", "demo");
        doAnswer(call -> {
            // 初始化资源时首段事务必须已经提交，授权事务还没有开始。
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(committed.queryForList(
                    "SELECT lifecycle, namespace_uid FROM platform_tenant_namespace WHERE id=?", "req"))
                    .singleElement().satisfies(row -> assertThat(row)
                            .containsEntry("LIFECYCLE", "ALLOCATING").containsEntry("NAMESPACE_UID", "uid"));
            return null;
        }).when(namespaces).ensureDefaultLimitRange("c1", "demo");
        doAnswer(call -> {
            markTransaction("grant");
            return null;
        }).when(provisioning).ensureRoleBinding("c1", "t1", "demo", "dev", "ns-admin");

        approval.executeWithoutResult(status -> {
            markTransaction("outer");
            // GPU 回调使用已核对的 UID，且必须早于分配记录插入。
            PlatformTenantNamespace row = gpu
                    ? service.createWithGpuQuota(request(), "req", "uid", this::checkQuotaBeforeInsert)
                    : service.createForRequest(request(), "req");
            assertThat(row.getLifecycle()).isEqualTo("ACTIVE");
            markTransaction("resumed");
            status.setRollbackOnly();
        });

        List<String> expected = gpu ? List.of("quota", "insert", "grant") : List.of("insert", "grant");
        assertThat(committed.queryForList("SELECT stage FROM tx_marker", String.class))
                .containsExactlyInAnyOrderElementsOf(expected);
        assertThat(allocations.selectByPrimaryKey("req").getLifecycle()).isEqualTo("ACTIVE");
        verify(namespaces).ensureDefaultLimitRange("c1", "demo");
        verify(secrets).ensureQuietly("c1", "t1", "demo");
    }

    private void checkQuotaBeforeInsert(String uid) {
        assertThat(uid).isEqualTo("uid");
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        assertThat(allocations.selectByPrimaryKey("req")).isNull();
        db.update("INSERT INTO tx_marker(stage) VALUES ('quota')");
    }

    /** 手动新建时先提交无 UID 的记录，再按分配 ID 创建空间并绑定 UID，最后才初始化资源。 */
    @Test
    void manualCreationBindsUidBetweenTheTwoTransactions() {
        emptyNamespace();
        when(admin.namespaceUid("c1", "demo")).thenReturn(null, "uid", "uid");
        when(admin.ensureRequestedNamespace(eq("c1"), eq("demo"), anyString(), isNull())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            PlatformTenantNamespace pending = allocations.selectByPrimaryKey(call.getArgument(2));
            assertThat(pending.getLifecycle()).isEqualTo("ALLOCATING");
            assertThat(pending.getNamespaceUid()).isNull();
            return "uid";
        });
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(allocations.selectByClusterAndNs("c1", "demo")).singleElement()
                    .extracting(PlatformTenantNamespace::getNamespaceUid).isEqualTo("uid");
            return null;
        }).when(namespaces).ensureDefaultLimitRange("c1", "demo");

        PlatformTenantNamespace row = service.create(request());
        assertThat(row.getId()).isNotBlank();
        assertThat(allocations.selectByPrimaryKey(row.getId()).getLifecycle()).isEqualTo("ACTIVE");
        verify(admin).ensureRequestedNamespace("c1", "demo", row.getId(), null);
        verify(namespaces).ensureDefaultLimitRange("c1", "demo");
    }

    /** 租户在首次校验后被禁用，首段事务中的写入必须回滚，不能开始准备授权。 */
    @Test
    void tenantDisabledWhileInsertingRollsBackTheFirstTransaction() {
        when(admin.ensureRequestedNamespace("c1", "demo", "req", null)).thenReturn("uid");
        when(tenants.lockEnabled("t1")).thenAnswer(call -> {
            markTransaction("insert");
            return null;
        });

        assertThatThrownBy(() -> service.createForRequest(request(), "req"))
                .hasMessage("租户已禁用或删除");
        assertThat(db.queryForList("SELECT stage FROM tx_marker", String.class)).isEmpty();
        assertThat(allocations.selectByPrimaryKey("req")).isNull();
        verifyNoInteractions(provisioning, secrets);
    }

    /** 授权异常只回滚第二段事务。失败信息在回滚后记录，原始异常继续交给调用方。 */
    @Test
    void authorizationRollsBackBeforeFailureIsRecorded() {
        when(admin.ensureRequestedNamespace("c1", "demo", "req", null)).thenReturn("uid");
        IllegalStateException failure = new IllegalStateException("secret-marker" + "错".repeat(1001));
        doAnswer(call -> {
            markTransaction("grant");
            throw failure;
        }).when(provisioning).ensureRoleBinding("c1", "t1", "demo", "dev", "ns-admin");

        assertThatThrownBy(() -> service.createForRequest(request(), "req")).isSameAs(failure);
        assertThat(db.queryForList("SELECT stage FROM tx_marker", String.class)).isEmpty();
        PlatformTenantNamespace failed = allocations.selectByPrimaryKey("req");
        assertThat(failed.getLifecycle()).isEqualTo("ALLOCATION_FAILED");
        assertThat(failed.getLifecycleError()).contains("分配").doesNotContain("错", "secret-marker").hasSizeLessThan(990);
        assertThat(failed.getNamespaceUid()).isEqualTo("uid");
        verifyNoInteractions(secrets);
    }

    /** 授权事务提交前，只有本连接可见 ACTIVE。提交失败后，同一申请仍能按原 UID 重试。 */
    @Test
    void failedGrantCommitRollsBackActivationAndAllowsTheSameRequestToRetry() {
        when(admin.ensureRequestedNamespace("c1", "demo", "req", null)).thenReturn("uid");
        when(admin.ensureRequestedNamespace("c1", "demo", "req", "uid")).thenReturn("uid");
        IllegalStateException failure = new IllegalStateException("授权事务提交失败");
        doAnswer(call -> {
            // 只在首次授权的提交前抛错，确保写入 ACTIVE 的 SQL 已经执行。
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    String sql = "SELECT lifecycle FROM platform_tenant_namespace WHERE id='req'";
                    assertThat(db.queryForObject(sql, String.class)).isEqualTo("ACTIVE");
                    assertThat(committed.queryForObject(sql, String.class)).isEqualTo("ALLOCATING");
                    throw failure;
                }
            });
            return null;
        }).doNothing().when(secrets).ensureQuietly("c1", "t1", "demo");

        assertThatThrownBy(() -> service.createForRequest(request(), "req")).isSameAs(failure);
        PlatformTenantNamespace failed = allocations.selectByPrimaryKey("req");
        assertThat(failed.getLifecycle()).isEqualTo("ALLOCATION_FAILED");
        assertThat(failed.getLifecycleError()).contains("分配", "授权").doesNotContain("事务提交失败");

        // 重试认领同一条记录，成功后清除上次的错误，不再执行首次插入的 CA 检查。
        PlatformTenantNamespace retried = service.createForRequest(request(), "req");
        assertThat(retried.getId()).isEqualTo("req");
        assertThat(retried.getNamespaceUid()).isEqualTo("uid");
        assertThat(allocations.selectByPrimaryKey("req").getLifecycle()).isEqualTo("ACTIVE");
        assertThat(allocations.selectByPrimaryKey("req").getLifecycleError()).isNull();
        verify(admin).checkCaStorage("c1", "demo");
        verify(admin).ensureRequestedNamespace("c1", "demo", "req", "uid");
    }

    /** 首次核验通过，授权前发现同名空间已被替换，不能给新空间打标签或绑定角色。 */
    @Test
    void namespaceReplacedAfterPreparingResourcesDoesNotReceiveAccess() {
        when(admin.ensureRequestedNamespace("c1", "demo", "req", null)).thenReturn("uid");
        when(admin.namespaceUid("c1", "demo")).thenReturn("uid", "replacement");
        assertThatThrownBy(() -> service.createForRequest(request(), "req"))
                .hasMessage("授权前空间已改变，请核实原空间 UID");
        assertThat(allocations.selectByPrimaryKey("req").getLifecycle()).isEqualTo("ALLOCATION_FAILED");
        verify(admin).ensureTenantSa("c1", "dev");
        verify(admin, never()).ensureAllocationLabel(any());
        verify(provisioning, never()).ensureRoleBinding(any(), any(), any(), any(), any());
        verifyNoInteractions(secrets);
    }

    /** 让两次接管都通过预览，验证同时插入时只有成功插入的分配会进入授权。 */
    @Test
    void concurrentAdoptionsGrantAccessOnlyOnce() throws Exception {
        emptyNamespace();
        CyclicBarrier previews = new CyclicBarrier(2);
        when(admin.recoveryPreview("c1", "demo")).thenAnswer(call -> {
            previews.await(10, TimeUnit.SECONDS);
            return new NamespaceRecoveryPreview("uid", 0, List.of(), List.of());
        });

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<String> first = workers.submit(this::adoptExistingNamespace);
            Future<String> second = workers.submit(this::adoptExistingNamespace);
            assertThat(List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("ACTIVE", "DUPLICATE");
        }
        assertThat(allocations.selectByClusterAndNs("c1", "demo")).singleElement()
                .extracting(PlatformTenantNamespace::getLifecycle).isEqualTo("ACTIVE");
        verify(admin, never()).ensureRequestedNamespace(any(), any(), any(), any());
        verify(provisioning).ensureRoleBinding("c1", "t1", "demo", "dev", "ns-admin");
    }

    private String adoptExistingNamespace() {
        AllocationCreateRequest req = request();
        req.setExpectedUid("uid");
        req.setConfirmation("demo");
        try {
            return service.create(req).getLifecycle();
        } catch (DuplicateKeyException duplicate) {
            // 两次预览均已通过，落后的一方沿用数据库唯一键冲突。
            return "DUPLICATE";
        }
    }

    /** 旧任务停在授权前。先拒绝未超时的抢占，再让新任务接替，最后验证旧任务无法覆盖新状态。 */
    @Test
    void supersededRetryCannotGrantOrOverwriteTheCurrentAttempt() throws Exception {
        db.update("""
                INSERT INTO platform_tenant_namespace(id, tenant_id, cluster_id, namespace, role_template_id,
                    namespace_uid, lifecycle) VALUES ('alloc', 't1', 'c1', 'demo', 'tpl', 'uid', 'ALLOCATION_FAILED')
                """);
        CountDownLatch prepared = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(call -> {
            prepared.countDown();
            assertThat(resume.await(15, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(admin).ensureTenantSa("c1", "dev");

        try (ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<PlatformTenantNamespace> old = worker.submit(() -> service.retry("alloc"));
            long nextAttempt;
            try {
                assertThat(prepared.await(10, TimeUnit.SECONDS)).isTrue();
                PlatformTenantNamespace pending = allocations.lock("alloc");
                assertThat(pending.getLifecycle()).isEqualTo("ALLOCATING");
                assertThatThrownBy(() -> service.retry("alloc")).hasMessage("分配状态已变化或仍在执行，请稍后再试");
                // 只改变测试库时间戳来模拟超时，再用生产 SQL 认领，避免依赖线程调度或等待十分钟。
                nextAttempt = pending.getLifecycleAttemptAt() + 1;
                db.update("UPDATE platform_tenant_namespace SET lifecycle_attempt_at=0 WHERE id='alloc'");
                assertThat(allocations.claimRetry("alloc", nextAttempt)).isOne();
            } finally {
                resume.countDown();
            }
            assertThatThrownBy(() -> old.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                    .hasRootCauseMessage("本次分配已被其他任务接替，请刷新");
            PlatformTenantNamespace current = allocations.lock("alloc");
            assertThat(current.getLifecycle()).isEqualTo("ALLOCATING");
            assertThat(current.getLifecycleAttemptAt()).isEqualTo(nextAttempt);
            assertThat(current.getLifecycleError()).isNull();
        }
        verify(admin, never()).ensureAllocationLabel(any());
        verify(provisioning, never()).ensureRoleBinding(any(), any(), any(), any(), any());
        verifyNoInteractions(secrets);
    }
}

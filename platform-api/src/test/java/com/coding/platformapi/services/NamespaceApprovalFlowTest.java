package com.coding.platformapi.services;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.*;
import com.coding.data.models.auth.*;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.services.NamespaceRequestService.Review;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.mybatis.spring.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 通过实际申请 Mapper 和事务验证命名空间审批、执行及重试结果。 */
class NamespaceApprovalFlowTest {
    private final ThreadLocal<String> actor = ThreadLocal.withInitial(() -> "alice");
    private final K8sLifecycleClient kube = mock(K8sLifecycleClient.class);
    private final NamespaceAllocationService provision = mock(NamespaceAllocationService.class);
    private NamespaceRequestService service;
    private final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    private final NamespaceService namespaces = mock(NamespaceService.class);
    private final K8sComponentClient gpuClient = mock();
    private TransactionTemplate tx;
    private JdbcTemplate db;
    private JdbcTemplate committed;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach void setup() throws Exception {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        DriverManagerDataSource ds = new DriverManagerDataSource(url);
        db = new JdbcTemplate(ds);
        // 独立连接只能看到已提交的数据，避免复用当前审批事务或 MyBatis 缓存。
        committed = new JdbcTemplate(new DriverManagerDataSource(url));
        db.execute("CREATE TABLE k8s_cluster(cluster_id VARCHAR PRIMARY KEY,cluster_name VARCHAR,enabled INT,deleted_at TIMESTAMP)");
        db.execute("INSERT INTO k8s_cluster VALUES ('c','测试集群',1,NULL)");
        db.execute("CREATE TABLE platform_tenant(id VARCHAR PRIMARY KEY,name VARCHAR)");
        db.execute("INSERT INTO platform_tenant VALUES ('t','测试租户')");
        db.execute("CREATE TABLE platform_namespace_request(id VARCHAR PRIMARY KEY, tenant_id VARCHAR,applicant VARCHAR,kind VARCHAR,allocation_id VARCHAR,namespace VARCHAR,cluster_id VARCHAR,purpose VARCHAR,expires_at BIGINT,quota_key VARCHAR,baseline DECIMAL,target_value DECIMAL,approved_value DECIMAL,quota_items_json VARCHAR,gpu_items_json VARCHAR,gpu_namespace_uid VARCHAR,source_request_id VARCHAR,previous_expires_at BIGINT,reviewer VARCHAR,reason VARCHAR,status VARCHAR DEFAULT 'PENDING',created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,reviewed_at TIMESTAMP,executor VARCHAR,execution_error VARCHAR,execution_attempt INT DEFAULT 0)");
        Configuration config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/NamespaceRequestMapper.xml"));
        NamespaceRequestMapper requests =
                new SqlSessionTemplate(factory.getObject()).getMapper(NamespaceRequestMapper.class);
        AuthContext auth = mock(AuthContext.class);
        when(auth.hatTenantId()).thenReturn("t");
        when(auth.current()).thenAnswer(i -> TokenUserInfo.builder().username(actor.get()).build());
        when(auth.isPlatformSide()).thenAnswer(i -> actor.get().startsWith("admin"));
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        service = new NamespaceRequestService(auth, requests, allocations, provision, namespaces, kube, tx, new NamespaceGpuRequests(gpuClient));
        when(kube.namespaceNameAvailable("c", "demo")).thenReturn(true);
        PlatformTenantNamespace resource = new PlatformTenantNamespace();
        resource.setClusterId("c");
        when(provision.createForRequest(any(),anyString())).thenReturn(resource);
    }

    private NamespaceRequest submit(String source) {
        NamespaceRequest r = new NamespaceRequest();
        r.setId(UUID.randomUUID().toString());
        r.setNamespace("demo");
        r.setClusterId("c");
        r.setKind("OPEN");
        r.setPurpose("试运行");
        r.setSourceRequestId(source);
        tx.executeWithoutResult(status -> service.submit(r));
        return r;
    }

    @Test void mixedGpuExpansionPersistsSnapshotAndRetriesByReadingBackAbsoluteLimits() {
        PlatformTenantNamespace allocated = new PlatformTenantNamespace();
        allocated.setId("allocation"); allocated.setNamespace("demo"); allocated.setTenantId("t");
        allocated.setLifecycle("ACTIVE"); allocated.setClusterId("c"); allocated.setNamespaceUid("uid");
        when(allocations.selectByPrimaryKey("allocation")).thenReturn(allocated);
        when(allocations.lock("allocation")).thenReturn(allocated);
        GpuRequestOptions original = gpuOptions(2L,null,1);
        GpuRequestOptions written = gpuOptions(4L,2L,2);
        when(gpuClient.gpuOptions(any())).thenReturn(original,original,original,written);
        NamespaceRequest form = new NamespaceRequest();
        form.setId(UUID.randomUUID().toString()); form.setKind("EXPAND"); form.setPurpose("模型训练");
        form.setAllocationId("allocation"); form.setGpuItems(List.of(
                new NamespaceRequest.GpuItem("4090",BigDecimal.valueOf(4),2L,"伪造",99L,null,null,null,null,null),
                new NamespaceRequest.GpuItem("a100",BigDecimal.valueOf(2),null,null,null,null,null,null,null,null)));
        tx.executeWithoutResult(status -> service.submit(form));
        List<NamespaceRequest.GpuItem> snapshot = service.mine().getFirst().getGpuItems();
        assertThat(snapshot).extracting(NamespaceRequest.GpuItem::product).containsExactly("RTX 4090","A100");
        assertThat(snapshot).extracting(NamespaceRequest.GpuItem::nominalGb).containsExactly(24L,80L);
        actor.set("admin1");
        List<GpuNamespaceQuota.Row> effectiveRows = written.rows().stream().map(r -> new GpuNamespaceQuota.Row(
                r.specId(),r.resourceKey(),r.mode(),r.hard(),r.used(),r.remaining())).toList();
        when(gpuClient.applyGpuQuotas(any())).thenReturn(new GpuNamespaceQuota.View(
                "uid",2,"PENDING","等待集群确认 secret-marker",effectiveRows));
        NamespaceRequest pending = service.review(new Review(form.getId(),true,"同意",false));
        assertThat(pending.getStatus()).isEqualTo("PROVISIONING");
        assertThat(pending.getExecutionError()).contains("等待").doesNotContain("secret-marker");
        when(gpuClient.gpuQuotas(any())).thenReturn(new GpuNamespaceQuota.View(
                "uid",2,"EFFECTIVE",null,effectiveRows));
        assertThat(service.review(new Review(form.getId(),true,null,true)).getStatus()).isEqualTo("APPROVED");
        verify(gpuClient,times(1)).applyGpuQuotas(argThat(change -> change.limits().equals(Map.of(
                "4090",BigDecimal.valueOf(4),"a100",BigDecimal.valueOf(2))) && change.revision() == 1));
        verifyNoInteractions(namespaces);
    }

    @Test void driftDetectedDuringReviewLeavesApplicationPendingAndRejectable() {
        GpuRequestOptions initial = gpuOptions(2L,null,1);
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId("one"); row.setTenantId("t"); row.setNamespace("demo");
        row.setNamespaceUid("uid"); row.setClusterId("c"); row.setLifecycle("ACTIVE");
        when(allocations.selectByPrimaryKey("one")).thenReturn(row);
        when(gpuClient.gpuOptions(any())).thenReturn(initial,gpuOptions(5L,null,2));
        NamespaceRequest request = new NamespaceRequest();
        request.setId(UUID.randomUUID().toString()); request.setAllocationId("one"); request.setPurpose("训练");
        request.setKind("EXPAND"); request.setGpuItems(List.of(new NamespaceRequest.GpuItem(
                "4090",BigDecimal.valueOf(4),2L,null,null,null,null,null,null,null)));
        tx.executeWithoutResult(s -> service.submit(request));
        actor.set("admin1");
        assertThatThrownBy(() -> service.review(new Review(request.getId(),true,"同意",false))).hasMessageContaining("上限");
        assertThat(service.reviewQueue(true).getFirst().getStatus()).isEqualTo("PENDING");
        assertThat(service.review(new Review(request.getId(),false,"请核对现行额度",false)).getStatus()).isEqualTo("REJECTED");
        verify(gpuClient,never()).applyGpuQuotas(any());
    }

    private GpuRequestOptions newNamespaceOptions() {
        return new GpuRequestOptions(null, 0, "NEW", List.of(new GpuRequestOptions.Option(
                "4090", "RTX 4090", 24L, "deviceclass.resource.kubernetes.io/4090", "DRA", null, null, null, 8L)));
    }

    private NamespaceRequest submitGpuOpen(Long expiresAt) {
        when(gpuClient.gpuOptions(new GpuNamespaceQuota.Query("c", null))).thenReturn(newNamespaceOptions());
        NamespaceRequest r = new NamespaceRequest();
        r.setKind("OPEN");
        r.setId(UUID.randomUUID().toString());
        r.setClusterId("c");
        r.setNamespace("demo");
        r.setExpiresAt(expiresAt);
        r.setPurpose("新项目");
        r.setGpuItems(List.of(new NamespaceRequest.GpuItem(
                "4090", BigDecimal.valueOf(4), null, null, null, null, null, null, null, null)));
        tx.executeWithoutResult(s -> service.submit(r));
        actor.set("admin1");
        return r;
    }

    /** 只移动测试记录的截止时间。要求上一阶段已提交，避免依赖真实等待或机器运行速度。 */
    private void expireCommittedRequest(String id, String expectedStatus) {
        assertThat(committed.update("""
                UPDATE platform_namespace_request SET expires_at = ?
                WHERE id = ? AND status = ? AND execution_attempt = 1 AND gpu_namespace_uid IS NULL
                """, System.currentTimeMillis() - 1, id, expectedStatus)).isOne();
    }

    private void assertExpiredWithoutAllocation(NamespaceRequest result, int attempt) {
        assertThat(result.getStatus()).isEqualTo("EXEC_FAILED");
        assertThat(result.getGpuNamespaceUid()).as("截止后不应取得新空间的 UID").isNull();
        assertThat(result.getAllocationId()).isNull();
        assertThat(result.getExecutionError()).contains("申请截止时间已过");
        assertThat(result.getExecutionAttempt()).isEqualTo(attempt);
        assertThat(result.getReviewer()).isEqualTo("admin1");
        assertThat(result.getReason()).isEqualTo("同意");
        verifyNoInteractions(provision);
        verify(namespaces, never()).quotaUpsert(any());
        verify(gpuClient, never()).applyGpuQuotas(any());
        verify(kube, never()).cleanupTenant(any());
    }

    /** 首次批准前已经到期时仍在审批事务内拒绝，不能把待审批申请改成执行失败。 */
    @Test
    void expiredBeforeApprovalRemainsPendingWithoutAnAttempt() {
        String id = submitGpuOpen(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)).getId();
        committed.update("UPDATE platform_namespace_request SET expires_at = ? WHERE id = ?", 1L, id);

        assertThatThrownBy(() -> service.review(new Review(id, true, "同意", false)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("申请截止时间已过");
        NamespaceRequest pending = service.reviewQueue(true).getFirst();
        assertThat(pending.getStatus()).isEqualTo("PENDING");
        assertThat(pending.getExecutionAttempt()).isZero();
        assertThat(pending.getReviewer()).isNull();
        verify(kube, never()).ensureRequestedNamespace(any(), any(), any(), any());
        verifyNoInteractions(provision);
        verify(namespaces, never()).quotaUpsert(any());
    }

    /** 首次执行在创建前失败，过期重试仍登记新批次，但不可再次下发创建。 */
    @Test
    void expiredGpuRetryDoesNotCreateNamespaceAndCanStillBeClosed() {
        String id = submitGpuOpen(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)).getId();
        when(kube.ensureRequestedNamespace("c", "demo", id, null))
                .thenThrow(new IllegalStateException("集群连接失败")).thenReturn("late-uid");
        NamespaceRequest first = service.review(new Review(id, true, "同意", false));
        assertThat(first.getExecutionError()).isEqualTo("集群连接失败");
        expireCommittedRequest(id, "EXEC_FAILED");

        actor.set("admin2");
        NamespaceRequest retried = service.review(new Review(id, true, null, true));
        assertExpiredWithoutAllocation(retried, 2);
        assertThat(retried.getExecutor()).isEqualTo("admin2");
        assertThat(retried.getReviewedAt()).isEqualTo(first.getReviewedAt());
        verify(kube, times(1)).ensureRequestedNamespace("c", "demo", id, null);

        NamespaceRequest closed = service.review(new Review(id, false, "已到期", true));
        assertThat(closed.getStatus()).isEqualTo("EXEC_CLOSED");
        assertThat(closed.getExecutionAttempt()).isEqualTo(2);
        assertThat(closed.getExecutionError()).contains("已到期", "申请截止时间已过");
    }

    /** 在审批已提交、执行事务尚未取锁的窗口让申请到期，首次执行也必须停止。 */
    @Test
    void gpuOpenExpiringAfterApprovalCommitStopsBeforeNamespaceCreation() {
        String id = submitGpuOpen(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)).getId();
        when(gpuClient.gpuOptions(new GpuNamespaceQuota.Query("c", null))).thenAnswer(call -> {
            // 审批复查 GPU 规格时注册回调，只有批准结果真正提交后才调整截止时间。
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    expireCommittedRequest(id, "PROVISIONING");
                }
            });
            return newNamespaceOptions();
        });
        when(kube.ensureRequestedNamespace("c", "demo", id, null)).thenReturn("late-uid");

        NamespaceRequest result = service.review(new Review(id, true, "同意", false));
        assertExpiredWithoutAllocation(result, 1);
        assertThat(result.getExecutor()).isEqualTo("admin1");
        verify(kube, never()).ensureRequestedNamespace(any(), any(), any(), any());
    }

    /** 下发后才跨过期限时，保留已创建空间的 UID，后续重试不能重新创建或清理该空间。 */
    @Test
    void expiryDuringCreationPreservesTheCommittedUidOnRetry() {
        String id = submitGpuOpen(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)).getId();
        long expiredAt = System.currentTimeMillis() - 1;
        when(kube.ensureRequestedNamespace("c", "demo", id, null)).thenAnswer(call -> {
            // 用当前持锁连接移动期限。下一段事务重新读到到期时间和已经提交的 UID。
            assertThat(db.update("UPDATE platform_namespace_request SET expires_at = ? WHERE id = ?", expiredAt, id))
                    .isOne();
            return "created-uid";
        });
        // 分配入口对过期请求的实际拒绝和零写入由 NamespaceAllocationTransactionTest 覆盖。
        when(provision.createWithGpuQuota(argThat(req -> Long.valueOf(expiredAt).equals(req.getExpiresAt())),
                eq(id), eq("created-uid"), any())).thenThrow(new CloudPlatformException(
                EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, "截止时间必须晚于当前时间"));

        NamespaceRequest failed = service.review(new Review(id, true, "同意", false));
        assertThat(failed.getStatus()).isEqualTo("EXEC_FAILED");
        assertThat(failed.getExecutionError()).contains("截止时间");
        assertThat(failed.getGpuNamespaceUid()).isEqualTo("created-uid");
        NamespaceRequest retried = service.review(new Review(id, true, null, true));
        assertThat(retried.getStatus()).isEqualTo("EXEC_FAILED");
        assertThat(retried.getExecutionAttempt()).isEqualTo(2);
        assertThat(retried.getExecutionError()).contains("截止时间");
        assertThat(retried.getGpuNamespaceUid()).isEqualTo("created-uid");
        assertThat(retried.getAllocationId()).isNull();
        verify(kube, times(1)).ensureRequestedNamespace(any(), any(), any(), any());
        verify(kube, never()).cleanupTenant(any());
        verify(gpuClient, never()).applyGpuQuotas(any());
    }

    /** 旧事务释放行锁后暂停失败回写，让另一管理员先完成过期重试。 */
    @Test
    void lateFailureCannotOverwriteAnExpiredRetry() throws Exception {
        String id = submitGpuOpen(System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1)).getId();
        CompletableFuture<Integer> completed = new CompletableFuture<>();
        CompletableFuture<Void> resume = new CompletableFuture<>();
        when(kube.ensureRequestedNamespace("c", "demo", id, null)).thenAnswer(call -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    completed.complete(status);
                    resume.orTimeout(15, TimeUnit.SECONDS).join();
                }
            });
            throw new IllegalStateException("第一次执行未能创建空间");
        }).thenReturn("late-uid");

        try (ExecutorService worker = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<NamespaceRequest> first = worker.submit(() -> {
                actor.set("admin1");
                return service.review(new Review(id, true, "同意", false));
            });
            try {
                assertThat(completed.get(10, TimeUnit.SECONDS)).isEqualTo(TransactionSynchronization.STATUS_ROLLED_BACK);
                expireCommittedRequest(id, "PROVISIONING");
                actor.set("admin2");
                assertExpiredWithoutAllocation(service.review(new Review(id, true, null, true)), 2);
            } finally {
                resume.complete(null);
            }
            // 第一批次的失败原因不能覆盖第二批次的过期提示和执行人。
            NamespaceRequest latest = first.get(10, TimeUnit.SECONDS);
            assertExpiredWithoutAllocation(latest, 2);
            assertThat(latest.getExecutor()).isEqualTo("admin2");
        }
        verify(kube, times(1)).ensureRequestedNamespace("c", "demo", id, null);
    }

    /** 尚在有效期内的重试仍能创建空间，进入分配前已经独立提交 UID。 */
    @Test
    void validGpuRetryCommitsUidBeforeAllocation() {
        long deadline = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(1);
        String id = submitGpuOpen(deadline).getId();
        when(kube.ensureRequestedNamespace("c", "demo", id, null))
                .thenThrow(new IllegalStateException("集群连接失败")).thenReturn("uid");
        assertThat(service.review(new Review(id, true, "同意", false)).getStatus()).isEqualTo("EXEC_FAILED");
        when(provision.createWithGpuQuota(any(), eq(id), eq("uid"), any())).thenAnswer(call -> {
            assertThat(committed.queryForObject("""
                    SELECT gpu_namespace_uid FROM platform_namespace_request
                    WHERE id = ? AND status = 'PROVISIONING' AND execution_attempt = 2
                    """, String.class, id)).isEqualTo("uid");
            PlatformTenantNamespace row = new PlatformTenantNamespace();
            row.setId(id);
            row.setClusterId("c");
            row.setNamespaceUid("uid");
            row.setLifecycle("ACTIVE");
            row.setExpiresAt(deadline);
            return row;
        });

        NamespaceRequest result = service.review(new Review(id, true, null, true));
        assertThat(result.getStatus()).isEqualTo("APPROVED");
        assertThat(result.getGpuNamespaceUid()).isEqualTo("uid");
        assertThat(result.getAllocationId()).isEqualTo(id);
        assertThat(result.getExecutionError()).isNull();
        verify(kube, times(2)).ensureRequestedNamespace("c", "demo", id, null);
    }

    @Test void firstOpenPinsActualUidAndShowsActualNamespaceOnFailedExecution() {
        NamespaceRequest r = submitGpuOpen(null);
        when(gpuClient.gpuOptions(new GpuNamespaceQuota.Query("c", "demo"))).thenReturn(gpuOptions(4L, null, 1));
        when(kube.ensureRequestedNamespace("c","demo",r.getId(),null)).thenReturn("uid");
        when(provision.createWithGpuQuota(any(),eq(r.getId()),eq("uid"),any())).thenThrow(new IllegalStateException("集群连接失败"));
        assertThat(service.review(new Review(r.getId(),true,"同意",false)).getStatus()).isEqualTo("EXEC_FAILED");
        assertThat(service.reviewGpu(r.getId()).namespaceUid()).isEqualTo("uid");
        verify(gpuClient).gpuOptions(new GpuNamespaceQuota.Query("c","demo"));
        service.review(new Review(r.getId(),true,null,true));
        verify(provision,times(2)).createWithGpuQuota(any(),eq(r.getId()),eq("uid"),any());
        verify(kube,times(1)).ensureRequestedNamespace(anyString(),anyString(),anyString(),isNull());
        NamespaceRequest closed = service.review(new Review(r.getId(),false,"已有其他方案",true));
        assertThat(closed.getStatus()).isEqualTo("EXEC_CLOSED");
        assertThat(closed.getReason()).isEqualTo("同意");
        assertThat(closed.getExecutionError()).contains("已有其他方案","集群连接失败");
        verify(kube,never()).cleanupTenant(any());
    }

    @Test void tenantCannotReadGpuBalancesForAnotherTenantsAllocation() {
        PlatformTenantNamespace foreign = new PlatformTenantNamespace();
        foreign.setTenantId("another");
        when(allocations.selectByPrimaryKey("other")).thenReturn(foreign);
        assertThatThrownBy(() -> service.gpuOptions(new NamespaceRequestService.GpuScope("c","other")))
                .hasMessageContaining("分配不存在");
        verifyNoInteractions(gpuClient);
    }

    private GpuRequestOptions gpuOptions(Long rtx,Long a100,long revision) {
        return new GpuRequestOptions("uid",revision,"EFFECTIVE",List.of(
                new GpuRequestOptions.Option("4090","RTX 4090",24L,"deviceclass.resource.kubernetes.io/4090","DRA",rtx,1L,null,8L),
                new GpuRequestOptions.Option("a100","A100",80L,"deviceclass.resource.kubernetes.io/a100","DRA",a100,null,null,8L)));
    }

    @Test void recoveryQueueShowsExpiredAllocationsAcrossTenantsOnlyToPlatform() {
        db.execute("CREATE TABLE platform_tenant_namespace(id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR, namespace VARCHAR, expires_at BIGINT, lifecycle VARCHAR, lifecycle_error VARCHAR, lifecycle_attempt_at BIGINT)");
        db.execute("INSERT INTO platform_tenant VALUES ('other','第二租户')");
        db.execute("""
            INSERT INTO platform_tenant_namespace(id,tenant_id,cluster_id,namespace,expires_at,lifecycle,lifecycle_error) VALUES
            ('1','t','c','first',20,'EXPIRED',NULL), ('2','other','c','second',10,'EXPIRED',NULL),
            ('3','t','c','stopped',5,'STOPPED',NULL), ('4','t','c','renewed',4102444800000,'ACTIVE',NULL),
            ('5','other','c','busy',30,'STOPPING','等待配额'), ('6','other','c','gone',40,'DELETING',NULL),
            ('7','t','c','returning',100,'RESTORING',NULL), ('8','t','c','expired',45,'ACTIVE','撤权失败')
            """);
        assertThatThrownBy(service::recoveryQueue).hasMessageContaining("平台管理员");
        actor.set("admin1");
        List<NamespaceRequestMapper.RecoveryRow> queue = service.recoveryQueue();
        assertThat(queue).extracting(NamespaceRequestMapper.RecoveryRow::id).containsExactly("2","1","3","5","6","8","7");
        assertThat(queue.getFirst().tenantName()).isEqualTo("第二租户");
        assertThat(queue.getFirst().clusterName()).isEqualTo("测试集群");
    }

    @Test void rejectResubmitWithdrawAndList() {
        NamespaceRequest first = submit(null);
        assertThatThrownBy(() -> submit(null)).hasMessageContaining("开通申请");
        actor.set("admin1");
        List<NamespaceRequest> queue = service.reviewQueue(true);
        assertThat(queue).hasSize(1);
        assertThat(queue.getFirst().getClusterName()).isEqualTo("测试集群");
        assertThat(queue.getFirst().getCreatedAt()).isNotNull();
        assertThat(service.review(new Review(first.getId(), false, "用途不清楚", false)).getStatus()).isEqualTo("REJECTED");
        actor.set("alice");
        NamespaceRequest second = submit(first.getId());
        actor.set("bob");
        assertThatThrownBy(() -> service.withdraw(second.getId())).hasMessageContaining("不存在");
        actor.set("alice");
        assertThat(tx.execute(status -> service.withdraw(second.getId())).getStatus()).isEqualTo("WITHDRAWN");
        assertThat(service.mine()).hasSize(2);
        actor.set("admin1");
        assertThat(service.review(new Review(second.getId(),true,"",false)).getStatus()).isEqualTo("WITHDRAWN");
        assertThat(service.reviewQueue(true)).isEmpty();
        assertThat(service.reviewQueue(false)).extracting(NamespaceRequest::getSourceRequestId).contains(first.getId());
        verifyNoInteractions(provision);
    }

    /** 两次查询之间用独立连接核对原始记录，防止把查询脱敏做成历史数据迁移。 */
    @Test void executionErrorsAreSafeOnWriteAndOnEveryHistoricalRead() {
        NamespaceRequest request = submit(null);
        String raw = "SELECT secret-marker FROM internal_table WHERE token=private";
        when(provision.createForRequest(any(), anyString())).thenThrow(new IllegalStateException(raw));
        actor.set("admin1");
        NamespaceRequest failed = service.review(new Review(request.getId(), true, "同意", false));
        assertThat(failed.getStatus()).isEqualTo("EXEC_FAILED");
        assertThat(failed.getExecutionError()).contains("执行失败").doesNotContain("secret-marker");
        String sql = "SELECT execution_error FROM platform_namespace_request WHERE id=?";
        assertThat(committed.queryForObject(sql, String.class, request.getId())).isEqualTo(failed.getExecutionError());

        db.update("UPDATE platform_namespace_request SET execution_error=? WHERE id=?", raw, request.getId());
        assertThat(service.list("t").getFirst().getExecutionError()).isEqualTo(failed.getExecutionError());
        assertThat(service.reviewQueue(true).getFirst().getExecutionError()).isEqualTo(failed.getExecutionError());
        actor.set("alice");
        assertThat(service.mine().getFirst().getExecutionError()).isEqualTo(failed.getExecutionError());
        assertThat(service.withdraw(request.getId()).getExecutionError()).isEqualTo(failed.getExecutionError());
        assertThat(committed.queryForObject(sql, String.class, request.getId())).isEqualTo(raw);

        // 固定配额键能定位到具体表单项，额外附带的文本不能随键名展示。
        String known = "当前上限已变化，请重新核对：requestsCpu";
        db.update("UPDATE platform_namespace_request SET execution_error=? WHERE id=?", known, request.getId());
        assertThat(service.mine().getFirst().getExecutionError()).isEqualTo(known);
        db.update("UPDATE platform_namespace_request SET execution_error=? WHERE id=?", known + raw, request.getId());
        assertThat(service.mine().getFirst().getExecutionError()).isEqualTo("当前上限已变化，请重新核对");
    }

    /** 历史记录的关闭原因来自审批人，旧异常只能以受控原因参与后续展示和写入。 */
    @Test void closingGpuExecutionKeepsOperatorReasonButDropsHistoricalTechnicalDetails() {
        NamespaceRequest request = submitGpuOpen(null);
        db.update("UPDATE platform_namespace_request SET status='EXEC_FAILED',execution_error=? WHERE id=?",
                "GPU 配额版本或原上限已变化：secret-marker", request.getId());
        actor.set("admin1");
        NamespaceRequest closed = service.review(new Review(request.getId(), false, "已核对配额", true));
        assertThat(closed.getExecutionError()).contains("已核对配额", "GPU 配额版本").doesNotContain("secret-marker");
        assertThat(committed.queryForObject("SELECT execution_error FROM platform_namespace_request WHERE id=?",
                String.class, request.getId())).isEqualTo(closed.getExecutionError());
        db.update("UPDATE platform_namespace_request SET execution_error=? WHERE id=?",
                "结束执行：管理员终止；上次执行：https://internal/secret-marker", request.getId());
        assertThat(service.reviewQueue(false).getFirst().getExecutionError())
                .contains("管理员终止").doesNotContain("secret-marker");
    }

    /** 到期提醒只写原有投递标记，查询不得改写生命周期错误或重复投递。 */
    @Test void expiryRemindersProtectLegacyMessagesAndRemainIdempotent() {
        db.execute("""
                CREATE TABLE platform_tenant_namespace(id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR,
                    namespace VARCHAR, expires_at BIGINT, lifecycle VARCHAR, lifecycle_error VARCHAR, lifecycle_attempt_at BIGINT,
                    role_template_id VARCHAR, create_time TIMESTAMP, namespace_uid VARCHAR)
                """);
        db.execute("""
                CREATE TABLE platform_namespace_reminder(allocation_id VARCHAR, expires_at BIGINT, days_left INT,
                    recipient VARCHAR, PRIMARY KEY(allocation_id, expires_at, days_left, recipient))
                """);
        db.update("""
                INSERT INTO platform_tenant_namespace(id,tenant_id,cluster_id,namespace,expires_at,lifecycle,lifecycle_error)
                VALUES ('a','t','c','demo',?,'ACTIVE','secret-marker')
                """, System.currentTimeMillis() + 60_000L);
        List<PlatformTenantNamespace> reminders = tx.execute(status -> service.reminders());
        assertThat(reminders).singleElement().satisfies(row -> {
            assertThat(row.getNamespace()).isEqualTo("demo");
            assertThat(row.getLifecycleError()).isNotBlank().doesNotContain("secret-marker");
        });
        List<PlatformTenantNamespace> second = tx.execute(status -> service.reminders());
        assertThat(second).isEmpty();
        assertThat(committed.queryForObject("SELECT lifecycle_error FROM platform_tenant_namespace WHERE id='a'",
                String.class)).isEqualTo("secret-marker");
    }

    /** 回收队列同时包含分配失败和回收阻塞，保留可操作的阻塞原因及原有归属信息。 */
    @Test void recoveryQueueRedactsLegacyAllocationFailuresWithoutLosingRecoveryGuidance() {
        db.execute("""
                CREATE TABLE platform_tenant_namespace(id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR,
                    namespace VARCHAR, expires_at BIGINT, lifecycle VARCHAR, lifecycle_error VARCHAR, lifecycle_attempt_at BIGINT)
                """);
        db.update("INSERT INTO platform_tenant_namespace VALUES ('a','t','c','demo',1,'ALLOCATION_FAILED','secret-marker',5)");
        db.update("INSERT INTO platform_tenant_namespace VALUES ('b','t','c','test',2,'STOPPING','有 Pod 使用临时 PVC，需先迁移数据',6)");
        actor.set("admin1");
        List<NamespaceRequestMapper.RecoveryRow> queue = service.recoveryQueue();
        assertThat(queue).hasSize(2);
        assertThat(queue.getFirst().lifecycleError()).contains("分配").doesNotContain("secret-marker");
        assertThat(queue.getFirst().lifecycleAttemptAt()).isEqualTo(5L);
        assertThat(queue.getLast().lifecycleError()).contains("临时 PVC");
        assertThat(committed.queryForObject("SELECT lifecycle_error FROM platform_tenant_namespace WHERE id='a'",
                String.class)).isEqualTo("secret-marker");
    }

    @Test void failureThenDifferentExecutorRetainsDecision() {
        NamespaceRequest request = submit(null);
        PlatformTenantNamespace resource = new PlatformTenantNamespace();
        resource.setClusterId("c");
        when(provision.createForRequest(any(),anyString())).thenThrow(new IllegalStateException("集群暂不可用")).thenReturn(resource);
        actor.set("admin1");
        NamespaceRequest failed = service.review(new Review(request.getId(),true,"同意试运行",false));
        assertThat(failed.getStatus()).isEqualTo("EXEC_FAILED");
        assertThat(failed.getExecutionError()).isEqualTo("集群暂不可用");
        assertThat(service.reviewQueue(true)).hasSize(1);
        actor.set("admin2");
        NamespaceRequest done = service.review(new Review(request.getId(),true,"",true));
        assertThat(done.getStatus()).isEqualTo("APPROVED");
        assertThat(done.getReviewedAt()).isEqualTo(failed.getReviewedAt());
        assertThat(done.getReason()).isEqualTo("同意试运行");
        assertThat(done.getReviewer()).isEqualTo("admin1");
        assertThat(done.getExecutor()).isEqualTo("admin2");
        assertThat(done.getExecutionError()).isNull();
    }

    @Test void concurrentOppositeDecisionsReturnSameWinner() throws Exception {
        String id = submit(null).getId();
        CyclicBarrier start = new CyclicBarrier(2);
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-NamespaceApprovalFlowTest-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<NamespaceRequest> yes =
                    pool.submit(() -> { actor.set("admin1"); start.await(5,TimeUnit.SECONDS); return service.review(new Review(id,true,"同意",false)); });
            Future<NamespaceRequest> no =
                    pool.submit(() -> { actor.set("admin2"); start.await(5,TimeUnit.SECONDS); return service.review(new Review(id,false,"驳回",false)); });
            NamespaceRequest a = yes.get(10, TimeUnit.SECONDS);
            NamespaceRequest b = no.get(10, TimeUnit.SECONDS);
            assertThat(a.getReviewer()).isEqualTo(b.getReviewer());
            assertThat(a.getReason()).isEqualTo(b.getReason());
            if ("admin2".equals(a.getReviewer())) {
                assertThat(a.getStatus()).isEqualTo("REJECTED");
                assertThat(b.getStatus()).isEqualTo("REJECTED");
                verifyNoInteractions(provision);
            } else {
                assertThat(a.getStatus()).isEqualTo("APPROVED");
                assertThat(b.getStatus()).isIn("PROVISIONING","APPROVED");
                verify(provision).createForRequest(any(),eq(id));
            }
        }
    }

    @Test void unavailableNameNeverEntersQueue() {
        when(kube.namespaceNameAvailable("c","demo")).thenReturn(false);
        assertThatThrownBy(() -> submit(null)).hasMessageContaining("占用");
        assertThat(service.mine()).isEmpty();
    }

    @Test void renewalAndExpansionApplyTheSubmittedTargets() {
        PlatformTenantNamespace space = new PlatformTenantNamespace();
        space.setId("existing");
        space.setTenantId("t");
        space.setNamespace("demo");
        space.setClusterId("c");
        space.setLifecycle("ACTIVE");
        space.setExpiresAt(System.currentTimeMillis() + 86400000);
        when(allocations.selectByPrimaryKey("existing")).thenReturn(space);
        when(allocations.lock("existing")).thenReturn(space);
        NamespaceRequest r = new NamespaceRequest();
        r.setKind("RENEW");
        r.setId(UUID.randomUUID().toString());
        r.setAllocationId("existing");
        r.setPurpose("延期");
        r.setExpiresAt(space.getExpiresAt()+86400000);
        tx.executeWithoutResult(status -> service.submit(r));
        actor.set("admin1");
        NamespaceRequest done = service.review(new Review(r.getId(),true,"同意", false));
        assertThat(done.getStatus()).isEqualTo("APPROVED");
        assertThat(done.getPreviousExpiresAt()).isEqualTo(space.getExpiresAt());
        verify(allocations).renew("existing",r.getExpiresAt(),"ACTIVE");
        actor.set("alice");
        NamespaceRequest expand = new NamespaceRequest();
        expand.setKind("EXPAND");
        expand.setId(UUID.randomUUID().toString());
        expand.setAllocationId("existing");
        expand.setPurpose("扩容");
        expand.setQuotaItems(List.of(new NamespaceRequest.QuotaItem("pods",BigDecimal.TEN,BigDecimal.valueOf(20),null)));
        ResourceQuotaDTO quota = new ResourceQuotaDTO();
        quota.setPods(10);
        when(namespaces.quotaGet("c","demo")).thenReturn(quota);
        tx.executeWithoutResult(status -> service.submit(expand));
        actor.set("admin1");
        assertThat(service.review(new Review(expand.getId(),true,"同意",false)).getStatus()).isEqualTo("APPROVED");
        verify(namespaces).quotaUpsert(argThat(q -> q.getQuota().getPods()==20));
    }
}

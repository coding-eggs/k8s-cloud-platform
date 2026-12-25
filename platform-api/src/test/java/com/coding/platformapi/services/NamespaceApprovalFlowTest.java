package com.coding.platformapi.services;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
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
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证 GPU 扩容审批结果的持久化。 */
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

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach void setup() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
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
                "uid",2,"PENDING","等待集群确认",effectiveRows));
        assertThat(service.review(new Review(form.getId(),true,"同意",false)).getStatus()).isEqualTo("PROVISIONING");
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

    @Test void firstOpenPinsActualUidAndShowsActualNamespaceOnFailedExecution() {
        GpuRequestOptions options = new GpuRequestOptions(null,0,"NEW",List.of(
                new GpuRequestOptions.Option("4090","RTX 4090",24L,"deviceclass.resource.kubernetes.io/4090","DRA",null,null,null,8L)));
        when(gpuClient.gpuOptions(any())).thenReturn(options,options,gpuOptions(4L,null,1));
        NamespaceRequest r = new NamespaceRequest();
        r.setKind("OPEN"); r.setId(UUID.randomUUID().toString()); r.setClusterId("c"); r.setNamespace("demo");
        r.setPurpose("新项目"); r.setGpuItems(List.of(new NamespaceRequest.GpuItem(
                "4090",BigDecimal.valueOf(4),null,null,null,null,null,null,null,null)));
        tx.executeWithoutResult(s -> service.submit(r));
        actor.set("admin1");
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

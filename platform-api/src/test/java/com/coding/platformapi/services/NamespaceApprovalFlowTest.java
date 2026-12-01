package com.coding.platformapi.services;

import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.*;
import com.coding.data.models.auth.*;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.services.NamespaceRequestService.Review;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.mybatis.spring.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class NamespaceApprovalFlowTest {
    private final ThreadLocal<String> actor = ThreadLocal.withInitial(() -> "alice");
    private final K8sLifecycleClient kube = mock(K8sLifecycleClient.class);
    private final NamespaceAllocationService provision = mock(NamespaceAllocationService.class);
    private NamespaceRequestService service;
    private final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    private final NamespaceService namespaces = mock(NamespaceService.class);
    private TransactionTemplate tx;
    private JdbcTemplate db;

    @BeforeEach void setup() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE k8s_cluster(cluster_id VARCHAR PRIMARY KEY,cluster_name VARCHAR,enabled INT,deleted_at TIMESTAMP)");
        db.execute("INSERT INTO k8s_cluster VALUES ('c','测试集群',1,NULL)");
        db.execute("CREATE TABLE platform_tenant(id VARCHAR PRIMARY KEY,name VARCHAR)");
        db.execute("INSERT INTO platform_tenant VALUES ('t','测试租户')");
        db.execute("CREATE TABLE platform_namespace_request(id VARCHAR PRIMARY KEY, tenant_id VARCHAR,applicant VARCHAR,kind VARCHAR,allocation_id VARCHAR,namespace VARCHAR,cluster_id VARCHAR,purpose VARCHAR,expires_at BIGINT,quota_key VARCHAR,baseline DECIMAL,target_value DECIMAL,approved_value DECIMAL,quota_items_json VARCHAR,source_request_id VARCHAR,previous_expires_at BIGINT,reviewer VARCHAR,reason VARCHAR,status VARCHAR DEFAULT 'PENDING',created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,reviewed_at TIMESTAMP,executor VARCHAR,execution_error VARCHAR,execution_attempt INT DEFAULT 0)");
        var config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(NamespaceRequestMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        var requests = new SqlSessionTemplate(factory.getObject()).getMapper(NamespaceRequestMapper.class);
        var auth = mock(AuthContext.class);
        when(auth.hatTenantId()).thenReturn("t");
        when(auth.current()).thenAnswer(i -> TokenUserInfo.builder().username(actor.get()).build());
        when(auth.isPlatformSide()).thenAnswer(i -> actor.get().startsWith("admin"));
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        service = new NamespaceRequestService(auth, requests, allocations, provision, namespaces, kube, tx);
        when(kube.namespaceNameAvailable("c", "demo")).thenReturn(true);
        var resource = new PlatformTenantNamespace();
        resource.setClusterId("c");
        when(provision.createForRequest(any(),anyString())).thenReturn(resource);
    }

    private NamespaceRequest submit(String source) {
        var r = new NamespaceRequest();
        r.setId(UUID.randomUUID().toString());
        r.setNamespace("demo");
        r.setClusterId("c");
        r.setKind("OPEN");
        r.setPurpose("试运行");
        r.setSourceRequestId(source);
        tx.executeWithoutResult(status -> service.submit(r));
        return r;
    }

    @Test void recoveryQueueShowsExpiredAllocationsAcrossTenantsOnlyToPlatform() {
        db.execute("CREATE TABLE platform_tenant_namespace(id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR, namespace VARCHAR, expires_at BIGINT, lifecycle VARCHAR, lifecycle_error VARCHAR)");
        db.execute("INSERT INTO platform_tenant VALUES ('other','第二租户')");
        db.execute("""
            INSERT INTO platform_tenant_namespace VALUES
            ('1','t','c','first',20,'EXPIRED',NULL), ('2','other','c','second',10,'EXPIRED',NULL),
            ('3','t','c','stopped',5,'STOPPED',NULL), ('4','t','c','renewed',100,'ACTIVE',NULL),
            ('5','other','c','busy',30,'STOPPING','等待配额'), ('6','other','c','gone',40,'DELETING',NULL),
            ('7','t','c','returning',100,'RESTORING',NULL)
            """);
        assertThatThrownBy(service::recoveryQueue).hasMessageContaining("平台管理员");
        actor.set("admin1");
        var queue = service.recoveryQueue();
        assertThat(queue).extracting(NamespaceRequestMapper.RecoveryRow::id).containsExactly("2","1","3","5","6");
        assertThat(queue.getFirst().tenantName()).isEqualTo("第二租户");
        assertThat(queue.getFirst().clusterName()).isEqualTo("测试集群");
    }

    @Test void rejectResubmitWithdrawAndList() {
        var first = submit(null);
        assertThatThrownBy(() -> submit(null)).hasMessageContaining("开通申请");
        actor.set("admin1");
        var queue = service.reviewQueue(true);
        assertThat(queue).hasSize(1);
        assertThat(queue.getFirst().getClusterName()).isEqualTo("测试集群");
        assertThat(queue.getFirst().getCreatedAt()).isNotNull();
        assertThat(service.review(new Review(first.getId(), false, "用途不清楚", false)).getStatus()).isEqualTo("REJECTED");
        actor.set("alice");
        var second = submit(first.getId());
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
        var request = submit(null);
        var resource = new PlatformTenantNamespace();
        resource.setClusterId("c");
        when(provision.createForRequest(any(),anyString())).thenThrow(new IllegalStateException("集群暂不可用")).thenReturn(resource);
        actor.set("admin1");
        var failed = service.review(new Review(request.getId(),true,"同意试运行",false));
        assertThat(failed.getStatus()).isEqualTo("EXEC_FAILED");
        assertThat(failed.getExecutionError()).isEqualTo("集群暂不可用");
        assertThat(service.reviewQueue(true)).hasSize(1);
        actor.set("admin2");
        var done = service.review(new Review(request.getId(),true,"",true));
        assertThat(done.getStatus()).isEqualTo("APPROVED");
        assertThat(done.getReviewedAt()).isEqualTo(failed.getReviewedAt());
        assertThat(done.getReason()).isEqualTo("同意试运行");
        assertThat(done.getReviewer()).isEqualTo("admin1");
        assertThat(done.getExecutor()).isEqualTo("admin2");
        assertThat(done.getExecutionError()).isNull();
    }

    @Test void concurrentOppositeDecisionsReturnSameWinner() throws Exception {
        var id = submit(null).getId();
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var yes = pool.submit(() -> { actor.set("admin1"); start.await(5,TimeUnit.SECONDS); return service.review(new Review(id,true,"同意",false)); });
            var no = pool.submit(() -> { actor.set("admin2"); start.await(5,TimeUnit.SECONDS); return service.review(new Review(id,false,"驳回",false)); });
            var a = yes.get(10, TimeUnit.SECONDS);
            var b = no.get(10, TimeUnit.SECONDS);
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
        var space = new PlatformTenantNamespace();
        space.setId("existing");
        space.setTenantId("t");
        space.setNamespace("demo");
        space.setClusterId("c");
        space.setLifecycle("ACTIVE");
        space.setExpiresAt(System.currentTimeMillis() + 86400000);
        when(allocations.selectByPrimaryKey("existing")).thenReturn(space);
        when(allocations.lock("existing")).thenReturn(space);
        var r = new NamespaceRequest();
        r.setKind("RENEW");
        r.setId(UUID.randomUUID().toString());
        r.setAllocationId("existing");
        r.setPurpose("延期");
        r.setExpiresAt(space.getExpiresAt()+86400000);
        tx.executeWithoutResult(status -> service.submit(r));
        actor.set("admin1");
        var done = service.review(new Review(r.getId(),true,"同意", false));
        assertThat(done.getStatus()).isEqualTo("APPROVED");
        assertThat(done.getPreviousExpiresAt()).isEqualTo(space.getExpiresAt());
        verify(allocations).renew("existing",r.getExpiresAt(),"ACTIVE");
        actor.set("alice");
        var expand = new NamespaceRequest();
        expand.setKind("EXPAND");
        expand.setId(UUID.randomUUID().toString());
        expand.setAllocationId("existing");
        expand.setPurpose("扩容");
        expand.setQuotaItems(java.util.List.of(new NamespaceRequest.QuotaItem("pods",java.math.BigDecimal.TEN,java.math.BigDecimal.valueOf(20),null)));
        var quota = new com.coding.common.models.k8s.dto.ResourceQuotaDTO();
        quota.setPods(10);
        when(namespaces.quotaGet("c","demo")).thenReturn(quota);
        tx.executeWithoutResult(status -> service.submit(expand));
        actor.set("admin1");
        assertThat(service.review(new Review(expand.getId(),true,"同意",false)).getStatus()).isEqualTo("APPROVED");
        verify(namespaces).quotaUpsert(argThat(q -> q.getQuota().getPods()==20));
    }
}

package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.system.PlatformAppCopyMapper;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.models.AppCopyRequest;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 验证并发确认应用复制时的事务行为。 */
class AppCopyTransactionIntegrationTest {
    private JdbcTemplate db;
    private AppCopyService service;
    private static final String LIVE_TAG = "v1@sha256:" + "a".repeat(64);
    private final AppCopyRequest request = new AppCopyRequest("test-app", "tenant", 7, "b", "prod", "orders", UUID.randomUUID().toString());

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach
    void setup() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("""
                CREATE TABLE platform_application (
                  allocation_id VARCHAR, namespace_uid VARCHAR,
                  id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR, namespace VARCHAR,
                  name VARCHAR, slug VARCHAR, display_name VARCHAR, description VARCHAR, status VARCHAR,
                  live_release_no INT DEFAULT 0, settings_json TEXT, settings_version INT DEFAULT 0,
                  created_by VARCHAR, created_at TIMESTAMP, updated_at TIMESTAMP, deleted_at TIMESTAMP,
                  UNIQUE(cluster_id, namespace, slug))
                """);
        db.execute("""
                CREATE TABLE platform_app_release (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY, app_id VARCHAR, release_no INT, snapshot_json TEXT,
                  objects_json TEXT, manifest TEXT, type VARCHAR, source_release_no INT, source_app_id VARCHAR,
                  promotion_key VARCHAR, promotion_services TEXT, note VARCHAR, status VARCHAR, created_by VARCHAR,
                  created_at TIMESTAMP)
                """);
        db.execute("""
                CREATE TABLE platform_app_service (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY, app_id VARCHAR, service_key VARCHAR, desired_json TEXT,
                  pending_delete TINYINT, version INT, created_at TIMESTAMP, updated_at TIMESTAMP)
                """);
        db.execute("""
                CREATE TABLE platform_app_copy (
                  target_app_id VARCHAR PRIMARY KEY, source_app_id VARCHAR, source_release_no INT,
                  request_id VARCHAR, pending_json TEXT, UNIQUE(source_app_id, request_id))
                """);
        db.execute("CREATE TABLE platform_tenant(id VARCHAR PRIMARY KEY, status INT, deleted_at TIMESTAMP)");
        db.execute("CREATE TABLE platform_application_resource(app_id VARCHAR, namespace VARCHAR, kind VARCHAR, name VARCHAR)");
        db.execute("CREATE TABLE k8s_cluster(cluster_id VARCHAR PRIMARY KEY, enabled INT, deleted_at TIMESTAMP)");
        db.execute("""
                CREATE TABLE platform_tenant_namespace(id VARCHAR PRIMARY KEY, tenant_id VARCHAR, cluster_id VARCHAR,
                   namespace VARCHAR, lifecycle VARCHAR, expires_at BIGINT, namespace_uid VARCHAR)
                """);
        db.execute("INSERT INTO platform_tenant VALUES ('tenant',1,NULL)");
        db.execute("INSERT INTO k8s_cluster VALUES ('a',1,NULL), ('b',1,NULL)");
        db.execute("INSERT INTO platform_tenant_namespace VALUES ('allocation','tenant','b','prod','ACTIVE',NULL,'ns-uid')");
        db.execute("""
                INSERT INTO platform_application(id,tenant_id,cluster_id,namespace,allocation_id,namespace_uid,name,slug,status,live_release_no)
                VALUES ('test-app','tenant','a','test','source','source-uid','orders','orders','READY',7)
                """);
        db.update("INSERT INTO platform_app_release(app_id,release_no,type,status,snapshot_json) VALUES ('test-app',7,'NORMAL','DEPLOYED',?)", """
                {"services":{"api":{"imageRepo":"repo/api","imageTag":"%s","replicas":3}},
                 "dependencies":[],"app":{"tracing":true}}
                """.formatted(LIVE_TAG));
        db.execute("""
                INSERT INTO platform_app_service(app_id,service_key,desired_json)
                VALUES ('test-app','api','{"imageRepo":"repo/api","imageTag":"draft-v2"}')
                """);
        db.execute("INSERT INTO platform_tenant_namespace VALUES ('source','tenant','a','test','ACTIVE',NULL,'source-uid')");
        Configuration config = new Configuration();
        config.setMapUnderscoreToCamelCase(true);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformAppCopyMapper.xml"),
                new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"),
                new ClassPathResource("mapper/system/PlatformApplicationMapper.xml"),
                new ClassPathResource("mapper/system/PlatformAppReleaseMapper.xml"),
                new ClassPathResource("mapper/system/PlatformAppServiceMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        PlatformApplicationMapper apps = session.getMapper(PlatformApplicationMapper.class);
        PlatformAppServiceMapper services = session.getMapper(PlatformAppServiceMapper.class);
        PlatformAppCopyMapper copies = session.getMapper(PlatformAppCopyMapper.class);
        AppCopyBindings bindings = new AppCopyBindings(copies, apps, services, mock(PlatformAppDependencyMapper.class),
                mock(PlatformMiddlewareInstanceMapper.class), mock(AppVolumeGuard.class));
        AppCopyService impl = new AppCopyService(apps, session.getMapper(PlatformAppReleaseMapper.class), services, copies, bindings,
                mock(AppControlPlaneGuard.class));
        TransactionInterceptor transactions = new TransactionInterceptor();
        transactions.setTransactionManager(new DataSourceTransactionManager(ds));
        transactions.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        ProxyFactory proxy = new ProxyFactory(impl);
        proxy.addAdvice(transactions);
        service = (AppCopyService) proxy.getProxy();
    }

    @Test
    void concurrentConfirmationsAndRetryReturnTheSameUnpublishedSnapshot() throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        String target;
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-AppCopyTransactionIntegrationTest-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<String> first = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return copy(); });
            Future<String> second = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return copy(); });
            target = first.get(15, TimeUnit.SECONDS);
            assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(target);
        }
        // The response may be lost before the source publishes its next version.
        db.update("UPDATE platform_application SET live_release_no=8 WHERE id='test-app'");
        assertThat(copy()).isEqualTo(target);
        assertThat(db.queryForObject("SELECT count(*) FROM platform_app_copy WHERE source_release_no=7", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM platform_application WHERE cluster_id='b' AND status='DRAFT' AND live_release_no=0", Integer.class)).isOne();
        String desired = db.queryForObject("SELECT desired_json FROM platform_app_service WHERE app_id=?", String.class, target);
        assertThat(AppSnapshot.parseMap(desired)).containsEntry("imageTag", LIVE_TAG).containsEntry("replicas", 3);
        assertThat(db.queryForObject("SELECT allocation_id FROM platform_application WHERE id=?", String.class, target)).isEqualTo("allocation");
        assertThat(db.queryForObject("SELECT namespace_uid FROM platform_application WHERE id=?", String.class, target)).isEqualTo("ns-uid");
        String settings = db.queryForObject("SELECT settings_json FROM platform_application WHERE id=?", String.class, target);
        assertThat(AppSnapshot.parseMap(settings)).containsEntry("tracing", true);
        assertThat(db.queryForObject("SELECT count(*) FROM platform_app_release WHERE app_id=?", Integer.class, target)).isZero();
    }

    @Test
    void copiesFromTwoSourcesCannotReserveTheSameWorkloadConcurrently() throws Exception {
        db.execute("""
                INSERT INTO platform_application(id,tenant_id,cluster_id,namespace,allocation_id,namespace_uid,name,slug,status,live_release_no)
                VALUES ('second-source','tenant','a','test','source','source-uid','other','other','READY',1)
                """);
        db.update("INSERT INTO platform_app_release(app_id,release_no,type,status,snapshot_json) VALUES ('second-source',1,'NORMAL','DEPLOYED',?)", """
                {"services":{"prod-api":{"imageRepo":"repo/other","imageTag":"v1"}}}
                """);
        AppCopyRequest first =
                new AppCopyRequest("test-app", "tenant", 7, "b", "prod", "shop-prod", UUID.randomUUID().toString());
        AppCopyRequest second =
                new AppCopyRequest("second-source", "tenant", 1, "b", "prod", "shop", UUID.randomUUID().toString());
        CyclicBarrier start = new CyclicBarrier(2);
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-AppCopyTransactionIntegrationTest-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<Boolean> a = pool.submit(() -> claimWorkload(first, start));
            Future<Boolean> b = pool.submit(() -> claimWorkload(second, start));
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM platform_app_copy", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM platform_application WHERE cluster_id='b'", Integer.class)).isOne();
    }

    private boolean claimWorkload(AppCopyRequest attempt, CyclicBarrier start) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            service.create(attempt, "tenant", "tester");
            return true;
        } catch (CloudPlatformException conflict) {
            assertThat(conflict.getMessage()).contains("shop-prod-api");
            return false;
        }
    }

    @Test
    void differentApplicationsCannotClaimTheSameLiveWorkloadInTheTargetNamespace() {
        db.execute("""
                INSERT INTO platform_application(id,tenant_id,cluster_id,namespace,name,slug,status,live_release_no)
                VALUES ('production-app','tenant','b','prod','orders','orders','READY',2)
                """);
        // Only the immutable release owns prod-api. It was already removed from this application's draft.
        db.update("INSERT INTO platform_app_release(app_id,release_no,type,status,snapshot_json) VALUES ('production-app',2,'NORMAL','DEPLOYED',?)", """
                {"services":{"prod-api":{"imageRepo":"repo/other","imageTag":"v2"}}}
                """);
        AppCopyRequest conflict =
                new AppCopyRequest("test-app", "tenant", 7, "b", "prod", "orders-prod", UUID.randomUUID().toString());
        assertThatThrownBy(() -> service.create(conflict, "tenant", "tester")).hasMessageContaining("orders-prod-api");
        assertThat(db.queryForObject("SELECT count(*) FROM platform_app_copy", Integer.class)).isZero();
    }

    @Test
    void differentRequestUsingTheSameWorkloadPrefixCannotOverwriteTheTarget() {
        String target = copy();
        AppCopyRequest conflict =
                new AppCopyRequest("test-app", "tenant", 7, "b", "prod", "ORDERS!", UUID.randomUUID().toString());
        assertThatThrownBy(() -> service.create(conflict, "tenant", "tester"))
                .hasMessageContaining("前缀");
        assertThat(copy()).isEqualTo(target);
        assertThat(db.queryForObject("SELECT count(*) FROM platform_app_copy", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM platform_app_service WHERE app_id=?", Integer.class, target)).isOne();
    }

    @Test
    void failedServiceWriteRollsBackAndSameRequestCanBeRetried() {
        db.execute("ALTER TABLE platform_app_service ADD CONSTRAINT reject_target CHECK (app_id='test-app')");
        assertThatThrownBy(this::copy).isInstanceOf(RuntimeException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM platform_application WHERE cluster_id='b'", Integer.class)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM platform_app_copy", Integer.class)).isZero();
        db.execute("ALTER TABLE platform_app_service DROP CONSTRAINT reject_target");
        assertThat(copy()).isNotBlank();
    }

    private String copy() {
        return service.create(request, "tenant", "tester").getId();
    }
}

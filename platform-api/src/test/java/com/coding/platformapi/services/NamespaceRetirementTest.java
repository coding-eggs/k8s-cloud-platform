package com.coding.platformapi.services;

import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

/** 验证命名空间回收期间旧任务的写入限制。 */
class NamespaceRetirementTest {
    JdbcTemplate db;
    PlatformTenantNamespaceMapper mapper;
    PlatformTenantNamespace row = new PlatformTenantNamespace();

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach void setup() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"));
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformTenantNamespaceMapper.class);
        row.setId("alloc");
        row.setClusterId("c");
        row.setTenantId("t");
        row.setNamespace("demo");
        row.setNamespaceUid("uid");
        db.execute("""
            CREATE TABLE platform_application(id VARCHAR,cluster_id VARCHAR,namespace VARCHAR,tenant_id VARCHAR,
                allocation_id VARCHAR, namespace_uid VARCHAR, name VARCHAR,deleted_at TIMESTAMP,updated_at TIMESTAMP);
            CREATE TABLE platform_middleware_instance(id VARCHAR,cluster_id VARCHAR,namespace VARCHAR,tenant_id VARCHAR,
                allocation_id VARCHAR, name VARCHAR,display_name VARCHAR,deleted_at TIMESTAMP,updated_at TIMESTAMP);
            ALTER TABLE platform_application ADD COLUMN live_release_no INT DEFAULT 2;
            CREATE TABLE platform_application_resource(app_id VARCHAR,revision INT,namespace VARCHAR,kind VARCHAR,name VARCHAR);
            INSERT INTO platform_application_resource VALUES ('app',1,'demo','HTTPRoute','old'),('app',2,'demo','HTTPRoute','current');
            CREATE TABLE platform_app_execution(id BIGINT,active_key VARCHAR);
            CREATE TABLE platform_application_reference(app_id VARCHAR,ref_type VARCHAR,ref_id VARCHAR);
            CREATE TABLE platform_app_dependency(app_id VARCHAR,instance_id VARCHAR);
            CREATE TABLE platform_middleware_operation(id BIGINT,instance_id VARCHAR,status VARCHAR);
            CREATE TABLE platform_middleware_expose(instance_id VARCHAR);
            CREATE TABLE platform_ingress_port(cluster_id VARCHAR,namespace VARCHAR,port INT,protocol VARCHAR,
                owner_kind VARCHAR,app_id VARCHAR,service_key VARCHAR,status VARCHAR,released_at TIMESTAMP,updated_at TIMESTAMP);
            CREATE TABLE platform_pipeline(id VARCHAR,cluster_id VARCHAR,namespace VARCHAR,name VARCHAR,allocation_id VARCHAR);
            CREATE TABLE platform_pipeline_run(id VARCHAR,pipeline_id VARCHAR,status VARCHAR,deploy_status VARCHAR,
                cluster_id VARCHAR,namespace VARCHAR,namespace_retired BOOLEAN DEFAULT false);
            INSERT INTO platform_pipeline_run VALUES ('run','p','SUCCEEDED',NULL,'c','demo',false);
            CREATE TABLE platform_snapshot_plan(allocation_id VARCHAR,cluster_id VARCHAR,namespace VARCHAR,tenant_id VARCHAR,
                pvc_name VARCHAR,local_time VARCHAR,platform_scope BOOLEAN);
            CREATE TABLE platform_snapshot_run(allocation_id VARCHAR,snapshot_name VARCHAR,state VARCHAR,cleanup_pending BOOLEAN);
            CREATE TABLE platform_namespace_request(id VARCHAR,allocation_id VARCHAR,kind VARCHAR,tenant_id VARCHAR,status VARCHAR,
                execution_error VARCHAR,reason VARCHAR);
            INSERT INTO platform_application(id,cluster_id,namespace,tenant_id,allocation_id,namespace_uid,name,deleted_at,updated_at) VALUES ('app','c','demo','t','alloc','uid','demo-app',NULL,NULL),
                ('outside','c','other','t','other','other','client',NULL,NULL);
            INSERT INTO platform_middleware_instance VALUES ('mw','c','demo','t','alloc','redis','db',NULL,NULL);
            INSERT INTO platform_middleware_expose VALUES ('mw');
            INSERT INTO platform_ingress_port VALUES ('c','demo',20001,'HTTPS','APP','app','web','ACTIVE',NULL,NULL),
                ('c','demo',20002,'TCP','MIDDLEWARE','mw','db','ACTIVE',NULL,NULL);
            INSERT INTO platform_pipeline VALUES ('p','c','demo','build','alloc');
            INSERT INTO platform_snapshot_plan VALUES ('alloc','c','demo','t','data','02:00',false);
            INSERT INTO platform_namespace_request VALUES ('q','alloc','RENEW','t','PENDING',NULL,NULL);
            """);
    }

    @Test void oldAttemptCannotWriteAfterRetry() {
        db.execute("""
            CREATE TABLE platform_tenant_namespace(id VARCHAR PRIMARY KEY,tenant_id VARCHAR,cluster_id VARCHAR,
                namespace VARCHAR,role_template_id VARCHAR,expires_at BIGINT,namespace_uid VARCHAR,
                lifecycle VARCHAR,lifecycle_error VARCHAR,lifecycle_attempt_at BIGINT)
            """);
        long now = System.currentTimeMillis();
        long old = now - 900_000L;
        row.setLifecycle("ALLOCATING");
        row.setLifecycleAttemptAt(old);
        row.setNamespaceUid(null);
        assertThat(mapper.insert(row)).isOne();
        assertThat(mapper.claimRetry("alloc",now)).isOne();
        assertThat(mapper.claimRetry("alloc",now + 1)).isZero();
        assertThat(mapper.bindUid("alloc","stale",old)).isZero();
        assertThat(mapper.finishAllocation("alloc",old,"ACTIVE",null)).isZero();
        assertThat(mapper.bindUid("alloc","uid",now)).isOne();
        assertThat(mapper.finishAllocation("alloc",now,"ACTIVE",null)).isOne();
        assertThat(mapper.finishAllocation("alloc",old,"ALLOCATION_FAILED","late")).isZero();
    }

    @Test void blockersAndOwnershipAreCheckedAgain() {
        mapper.requireDeletable(row);
        assertThat(mapper.adoptionConflicts(row)).hasSize(6);
        db.execute("INSERT INTO platform_application_reference VALUES ('outside','MIDDLEWARE_INSTANCE','mw')");
        assertThatThrownBy(() -> mapper.requireDeletable(row)).hasMessageContaining("client");
        db.execute("DELETE FROM platform_application_reference");
        db.execute("INSERT INTO platform_app_dependency VALUES ('outside','mw')");
        assertThatThrownBy(() -> mapper.requireDeletable(row)).hasMessageContaining("client");
        db.execute("DELETE FROM platform_app_dependency");
        db.execute("UPDATE platform_pipeline SET allocation_id=NULL");
        assertThatThrownBy(() -> mapper.requireDeletable(row)).hasMessageContaining("流水线归属");
        db.execute("DELETE FROM platform_pipeline");
        db.execute("INSERT INTO platform_app_execution VALUES (1,'app')");
        assertThatThrownBy(() -> mapper.requireDeletable(row)).hasMessageContaining("发布");
    }

    @Test void onlyOriginalObjectsAreRetiredAndCooldownIsPreserved() {
        db.execute("INSERT INTO platform_application_reference VALUES ('app','MIDDLEWARE_INSTANCE','mw')");
        assertThat(mapper.impact(row)).hasSize(8).extracting(PlatformTenantNamespaceMapper.Impact::detail)
                .contains("HTTPRoute / current").doesNotContain("HTTPRoute / old");
        row.setId("replacement");
        assertThat(mapper.releasePorts(row)).isZero();
        assertThat(mapper.removePipelines(row)).isZero();
        assertThat(mapper.retireApplications(row)).isZero();
        assertThat(mapper.retireMiddleware(row)).isZero();
        row.setId("alloc");
        assertThat(mapper.releasePorts(row)).isEqualTo(2);
        assertThat(mapper.releasePorts(row)).isZero();
        assertThat(mapper.removeReferences(row)).isOne();
        assertThat(mapper.removeExposures(row)).isOne();
        assertThat(mapper.retirePipelineRuns(row)).isOne();
        assertThat(db.queryForObject("SELECT namespace_retired FROM platform_pipeline_run WHERE id='run'",Boolean.class)).isTrue();
        assertThat(mapper.removePipelines(row)).isOne();
        assertThat(mapper.removePlans(row)).isOne();
        assertThat(mapper.closeRequests(row)).isOne();
        assertThat(mapper.retireApplications(row)).isOne();
        assertThat(mapper.retireMiddleware(row)).isOne();
        assertThat(mapper.impact(row)).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM platform_ingress_port WHERE status='RELEASED' AND released_at IS NOT NULL",Integer.class)).isEqualTo(2);
    }
}

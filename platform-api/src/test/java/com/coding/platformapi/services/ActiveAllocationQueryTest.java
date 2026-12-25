package com.coding.platformapi.services;

import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.data.models.k8s.PlatformAlertEventQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证命名空间分配状态对业务查询范围的限制。 */
class ActiveAllocationQueryTest {
    private JdbcTemplate db;
    private PlatformTenantNamespaceMapper allocations;
    private PlatformTenantMapper tenants;
    private PlatformApplicationMapper apps;
    private PlatformMiddlewareInstanceMapper middleware;
    private PlatformAlertEventMapper alerts;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach
    void setup() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("create table platform_tenant(id varchar primary key, status int, deleted_at timestamp)");
        db.execute("create table k8s_cluster(cluster_id varchar primary key, cluster_name varchar, enabled int, deleted_at timestamp)");
        db.execute("""
                create table platform_tenant_namespace(id varchar primary key, tenant_id varchar, cluster_id varchar,
                  namespace varchar, lifecycle varchar, expires_at bigint, namespace_uid varchar, lifecycle_error varchar,
                  role_template_id varchar, create_time timestamp, lifecycle_attempt_at bigint)
                """);
        db.execute("""
                create table platform_application(id varchar primary key, tenant_id varchar, cluster_id varchar,
                  namespace varchar, allocation_id varchar, namespace_uid varchar, name varchar, slug varchar,
                  display_name varchar, description varchar, status varchar, live_release_no int, settings_json text,
                  settings_version int, created_by varchar, created_at timestamp, updated_at timestamp, deleted_at timestamp)
                """);
        db.execute("""
                create table platform_middleware_instance(id varchar primary key, allocation_id varchar, tenant_id varchar, cluster_id varchar,
                  namespace varchar, code varchar, mode varchar, name varchar, display_name varchar, version varchar,
                  spec_json text, status varchar, message varchar, app_id varchar, app_node_id varchar, created_by varchar,
                  created_at timestamp, updated_at timestamp, deleted_at timestamp)
                """);
        db.execute("insert into platform_tenant values ('a',1,null),('b',1,null)");
        db.execute("insert into k8s_cluster values ('c','cluster',1,null),('d','other',1,null)");
        db.execute("""
                insert into platform_tenant_namespace(id,tenant_id,cluster_id,namespace,lifecycle,expires_at,namespace_uid) values
                  ('live','a','c','demo','ACTIVE',null,'original'),
                  ('future','a','d','demo','ACTIVE',4102444800000,'second'),
                  ('overdue','a','c','overdue','ACTIVE',1,'late'),
                  ('expired','a','c','expired','EXPIRED',1,'old'),
                  ('paused','a','c','paused','STOPPED',null,'paused'),
                  ('stop','a','c','stop','STOPPING',null,'stop'),
                  ('restore','a','c','restore','RESTORING',null,'restore'),
                  ('delete','a','c','delete','DELETING',null,'delete'),
                  ('other','b','c','other','ACTIVE',null,'other')
                """);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"),
                new ClassPathResource("mapper/auth/PlatformTenantMapper.xml"),
                new ClassPathResource("mapper/k8s/PlatformAlertEventMapper.xml"),
                new ClassPathResource("mapper/system/PlatformApplicationMapper.xml"),
                new ClassPathResource("mapper/system/PlatformMiddlewareInstanceMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        tenants = session.getMapper(PlatformTenantMapper.class);
        allocations = session.getMapper(PlatformTenantNamespaceMapper.class);
        apps = session.getMapper(PlatformApplicationMapper.class);
        middleware = session.getMapper(PlatformMiddlewareInstanceMapper.class);
        alerts = session.getMapper(PlatformAlertEventMapper.class);
    }

    @Test void alertReadsHandlingAndCountsRespectTheCurrentAllocationAtEventStart() {
        db.execute("""
                create table platform_alert_event(id bigint primary key, cluster_id varchar, namespace varchar,
                  alertname varchar default 'HighCPU', severity varchar default 'critical', status varchar default 'firing',
                  fingerprint varchar, labels varchar, annotations varchar, starts_at timestamp(3), ends_at timestamp,
                  received_at timestamp default current_timestamp)
                """);
        db.update("update platform_tenant_namespace set create_time='2026-02-01' where cluster_id='c'");
        db.update("update platform_tenant_namespace set create_time='2026-01-01' where cluster_id='d'");
        db.execute("""
                insert into platform_alert_event(id,cluster_id,namespace,starts_at) values
                  (1,'c','demo','2026-01-31 23:59:59.999'),
                  (2,'c','demo','2026-02-01 00:00:00'),
                  (3,'c','overdue','2026-02-02'),
                  (4,'c','other','2026-02-02'),
                  (5,'d','demo','2026-01-25')
                """);
        PlatformAlertEventQuery q = new PlatformAlertEventQuery();
        q.setClusterId("c");
        q.setTenantId("a");
        q.setLimit(1);
        assertThat(alerts.query(q)).extracting(PlatformAlertEvent::getId).containsExactly(2L);
        assertThat(alerts.lockEvent(1L, "a")).isNull();
        assertThat(alerts.lockEvent(2L, "a")).isNotNull();
        assertThat(alerts.countFiringByNamespace("c", List.of("demo", "other"), "a"))
                .containsExactly(new PlatformAlertEventMapper.NamespaceSeverityCount("demo", "critical", 1));
        q.setTenantId("unallocated");
        assertThat(alerts.query(q)).isEmpty();
        q.setTenantId("a");
        q.setNamespace("other");
        assertThat(alerts.query(q)).isEmpty();
        q.setNamespace("demo");
        q.setClusterId("d");
        assertThat(alerts.query(q)).extracting(PlatformAlertEvent::getId).containsExactly(5L);

        db.update("update platform_tenant_namespace set create_time=null where id='live'");
        assertThat(alerts.lockEvent(2L, "a")).isNull();
        assertThat(alerts.lockEvent(1L, null)).isNotNull();
        assertThat(alerts.countFiringByNamespace("c", List.of("demo"), null))
                .containsExactly(new PlatformAlertEventMapper.NamespaceSeverityCount("demo", "critical", 2));
    }

    @Test void businessReadsExcludeExpiredRowsBeforeReconciliationButManagementRetainsThem() {
        assertThat(allocations.listActiveByTenant("a")).extracting(PlatformTenantNamespace::getClusterName).contains("cluster");
        assertThat(allocations.listActiveByTenant("a")).extracting(PlatformTenantNamespace::getId)
                .containsExactly("live", "future");
        assertThat(allocations.listActiveByCluster("c")).extracting(PlatformTenantNamespace::getId)
                .containsExactly("live", "other");
        assertThat(allocations.listAllActive()).hasSize(3);
        assertThat(allocations.listByTenantAndCluster("a","c")).extracting(PlatformTenantNamespace::getId)
                .containsExactly("live");
        assertThat(allocations.listByTenantWithClusterName("a")).hasSize(8);
        assertThat(allocations.listByTenant("a")).hasSize(8);
        assertThat(allocations.selectByTenantClusterNs("a","c","overdue")).isNull();
        assertThat(tenants.hasNamespaceAccess("a","c","overdue")).isFalse();
        assertThat(tenants.hasNamespaceAccess("a","c","other")).isFalse();
        assertThat(tenants.hasNamespaceAccess("a","c","demo")).isTrue();
        assertThat(tenants.listClusterIdsByTenant("a")).containsExactlyInAnyOrder("c","d");
    }

    @Test void disabledAndDeletedParentsCloseBothListAndDirectAccess() {
        db.update("update k8s_cluster set enabled=0 where cluster_id='c'");
        db.update("update k8s_cluster set deleted_at=current_timestamp where cluster_id='d'");
        assertThat(tenants.hasClusterAccess("a","c")).isFalse();
        assertThat(allocations.listActiveByTenant("a")).isEmpty();
        assertThat(allocations.selectByTenantClusterNs("a","d","demo")).isNull();
        db.update("update k8s_cluster set enabled=1,deleted_at=null");
        db.update("update platform_tenant set status=0 where id='a'");
        db.update("update platform_tenant set deleted_at=current_timestamp where id='b'");
        assertThat(allocations.listAllActive()).isEmpty();
        assertThat(tenants.hasNamespaceAccess("b","c","other")).isFalse();
        assertThat(allocations.listByCluster("c")).hasSize(8);
    }

    @Test void applicationAndMiddlewareDetailsFollowListAndSearchVisibility() {
        db.execute("insert into platform_application(id,tenant_id,cluster_id,namespace,allocation_id,namespace_uid,name) "
                + "values ('app','a','c','demo','live','original','test')");
        db.execute("insert into platform_middleware_instance(id,tenant_id,cluster_id,namespace,code,allocation_id) "
                + "values ('db','a','c','demo','mysql','live')");
        assertThat(apps.selectAccessibleById("app","a")).isNotNull();
        assertThat(apps.selectAccessibleById("app","b")).isNull();
        assertThat(apps.searchActive("a","c",null,"test")).hasSize(1);
        assertThat(middleware.selectByTenant("a",null)).hasSize(1);
        assertThat(middleware.selectAccessibleById("db","a")).isNotNull();
        db.update("update platform_tenant_namespace set expires_at=1 where id='live'");
        assertThat(apps.selectByTenant("a",null)).isEmpty();
        assertThat(apps.selectAccessibleById("app","a")).isNull();
        assertThat(apps.searchActive("a","c",null,"test")).isEmpty();
        assertThat(middleware.selectAccessibleById("db","a")).isNull();
        assertThat(middleware.selectByTenant("a",null)).isEmpty();
        assertThat(apps.selectByTenant(null,null)).hasSize(1);
        assertThat(middleware.selectByPrimaryKey("db")).isNotNull();
        db.update("update platform_tenant_namespace set expires_at=null, namespace_uid='replacement' where id='live'");
        assertThat(apps.selectAccessibleById("app","a")).isNull();
        db.update("update platform_tenant_namespace set namespace_uid='original',id='new' where id='live'");
        assertThat(apps.selectByTenant("a","c")).isEmpty();
        assertThat(middleware.selectAccessibleById("db","a")).isNull();
        assertThat(apps.searchActive("a","c","demo","test")).isEmpty();
    }
}

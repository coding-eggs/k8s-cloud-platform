package com.coding.platformapi.services;

import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ActiveAllocationQueryTest {
    private JdbcTemplate db;
    private PlatformTenantNamespaceMapper allocations;
    private PlatformTenantMapper tenants;
    private PlatformApplicationMapper apps;
    private PlatformMiddlewareInstanceMapper middleware;

    @BeforeEach
    void setup() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("create table platform_tenant(id varchar primary key, status int, deleted_at timestamp)");
        db.execute("create table k8s_cluster(cluster_id varchar primary key, cluster_name varchar, enabled int, deleted_at timestamp)");
        db.execute("""
                create table platform_tenant_namespace(id varchar primary key, tenant_id varchar, cluster_id varchar,
                  namespace varchar, lifecycle varchar, expires_at bigint, namespace_uid varchar, lifecycle_error varchar,
                  role_template_id varchar, create_time timestamp)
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
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"),
                new ClassPathResource("mapper/auth/PlatformTenantMapper.xml"),
                new ClassPathResource("mapper/system/PlatformApplicationMapper.xml"),
                new ClassPathResource("mapper/system/PlatformMiddlewareInstanceMapper.xml"));
        var session = new SqlSessionTemplate(factory.getObject());
        tenants = session.getMapper(PlatformTenantMapper.class);
        allocations = session.getMapper(PlatformTenantNamespaceMapper.class);
        apps = session.getMapper(PlatformApplicationMapper.class);
        middleware = session.getMapper(PlatformMiddlewareInstanceMapper.class);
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

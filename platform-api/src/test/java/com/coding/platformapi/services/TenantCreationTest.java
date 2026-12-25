package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.auth.*;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.auth.PlatformUser;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.TenantCreateRequest;
import com.coding.platformapi.models.TenantKeyRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证租户负责人不合法时创建事务的回滚。 */
class TenantCreationTest {
    private final PlatformTenantNamespaceMapper spaces = mock(PlatformTenantNamespaceMapper.class);
    private final K8sLifecycleClient kube = mock(K8sLifecycleClient.class);
    private final HarborRegistryService harbor = mock(HarborRegistryService.class);
    private final AuthorizationInvalidation invalidation = mock(AuthorizationInvalidation.class);
    private PlatformTenantMapper tenants;
    private TenantService service;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach void setUp() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE platform_tenant(id VARCHAR PRIMARY KEY, name VARCHAR, service_account VARCHAR UNIQUE, "
                + "status TINYINT, created_at TIMESTAMP, updated_at TIMESTAMP, deleted_at TIMESTAMP)");
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"),
                new ClassPathResource("mapper/auth/PlatformTenantMapper.xml"));
        tenants = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformTenantMapper.class);
        PlatformUserMapper users = mock(PlatformUserMapper.class);
        PlatformUserRoleMapper roles = mock(PlatformUserRoleMapper.class);
        PlatformUser owner = new PlatformUser();
        owner.setStatus((byte) 1);
        when(users.selectByPrimaryKey("platform-user")).thenReturn(owner);
        when(roles.selectRoleCodesByUser("platform-user")).thenReturn(List.of("admin"));
        TenantMemberService members = new TenantMemberService(mock(PlatformUserTenantMapper.class), mock(PlatformUserTenantRoleMapper.class),
                mock(PlatformRoleMapper.class), users, roles, kube, invalidation);
        service = new TenantService(tenants, spaces, mock(K8sProvisioningService.class),
                kube, members, harbor, mock(RegistryPullSecretService.class),
                new TransactionTemplate(new DataSourceTransactionManager(ds)), invalidation);
    }

    @Test void rejectedOwnerRollsBackTenantAndAllowsRetryWithSameServiceAccount() {
        TenantCreateRequest req = new TenantCreateRequest();
        req.setName("test");
        req.setServiceAccount("test");
        req.setStatus(0);
        req.setOwnerUserId("platform-user");
        assertThatThrownBy(() -> service.create(req)).isInstanceOf(CloudPlatformException.class).hasMessageContaining("平台角色");
        assertThat(tenants.selectByServiceAccount("test")).isNull();
        req.setOwnerUserId("missing-user");
        assertThatThrownBy(() -> service.create(req)).isInstanceOf(CloudPlatformException.class).hasMessageContaining("负责人不存在");
        assertThat(tenants.selectByServiceAccount("test")).isNull();
        req.setOwnerUserId(null);
        PlatformTenant tenant = service.create(req);
        assertThat(tenant.getId()).isEqualTo(tenants.selectByServiceAccount("test").getId());
    }

    @Test void deletionRequiresCompletedNamespaceRecoveryBeforeTenantCleanup() {
        TenantCreateRequest req = new TenantCreateRequest();
        req.setName("test");
        req.setServiceAccount("test");
        req.setStatus(0);
        PlatformTenant tenant = service.create(req);
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setClusterId("cluster");
        row.setNamespace("demo");
        when(spaces.listByTenant(tenant.getId())).thenReturn(List.of(row));
        TenantKeyRequest key = new TenantKeyRequest();
        key.setId(tenant.getId());
        for (String lifecycle : List.of("ACTIVE", "DELETING")) {
            row.setLifecycle(lifecycle);
            assertThatThrownBy(() -> service.delete(key))
                    .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(10050);
                        assertThat(error.getMsg()).contains("请先完成命名空间回收", "cluster/demo");
                    });
            assertThat(tenants.selectByPrimaryKey(tenant.getId())).isNotNull();
            verifyNoInteractions(kube, harbor, invalidation);
        }

        when(spaces.listByTenant(tenant.getId())).thenReturn(List.of());
        service.delete(key);
        assertThat(tenants.selectByPrimaryKey(tenant.getId())).isNull();
        verify(invalidation).tenant(tenant.getId());
        verify(kube).cleanupTenant(argThat(reqBody -> tenant.getId().equals(reqBody.getTenantId())));
        verify(harbor).onTenantDeleted(tenant.getId());
    }
}

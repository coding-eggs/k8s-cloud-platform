package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.auth.*;
import com.coding.data.models.auth.PlatformUser;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.TenantCreateRequest;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TenantCreationTest {
    @Test void rejectedOwnerRollsBackTenantAndAllowsRetryWithSameServiceAccount() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE platform_tenant(id VARCHAR PRIMARY KEY, name VARCHAR, service_account VARCHAR UNIQUE, "
                + "status TINYINT, created_at TIMESTAMP, updated_at TIMESTAMP, deleted_at TIMESTAMP)");
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"),
                new ClassPathResource("mapper/auth/PlatformTenantMapper.xml"));
        var tenants = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformTenantMapper.class);
        var users = mock(PlatformUserMapper.class);
        var roles = mock(PlatformUserRoleMapper.class);
        var owner = new PlatformUser();
        owner.setStatus((byte) 1);
        when(users.selectByPrimaryKey("platform-user")).thenReturn(owner);
        when(roles.selectRoleCodesByUser("platform-user")).thenReturn(List.of("admin"));
        var members = new TenantMemberService(mock(PlatformUserTenantMapper.class), mock(PlatformUserTenantRoleMapper.class),
                mock(PlatformRoleMapper.class), users, roles, mock(com.coding.platformapi.k8s.K8sLifecycleClient.class), org.mockito.Mockito.mock(com.coding.platformapi.services.AuthorizationInvalidation.class));
        var spaces = mock(PlatformTenantNamespaceMapper.class);
        var service = new TenantService(tenants, spaces, mock(K8sProvisioningService.class),
                mock(K8sLifecycleClient.class), members, mock(HarborRegistryService.class), mock(RegistryPullSecretService.class),
                new TransactionTemplate(new DataSourceTransactionManager(ds)), org.mockito.Mockito.mock(com.coding.platformapi.services.AuthorizationInvalidation.class));
        var req = new TenantCreateRequest();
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
        var tenant = service.create(req);
        assertThat(tenant.getId()).isEqualTo(tenants.selectByServiceAccount("test").getId());
        var row = new com.coding.data.models.auth.PlatformTenantNamespace();
        row.setClusterId("cluster");
        row.setNamespace("demo");
        row.setLifecycle("DELETING");
        when(spaces.listByTenant(tenant.getId())).thenReturn(java.util.List.of(row));
        var key = new com.coding.platformapi.models.TenantKeyRequest();
        key.setId(tenant.getId());
        assertThatThrownBy(() -> service.delete(key)).hasMessageContaining("cluster/demo");
        assertThat(tenants.selectByServiceAccount("test")).isNotNull();
    }
}

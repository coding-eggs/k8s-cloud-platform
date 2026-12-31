package com.coding.k8score.factory;

import com.coding.data.models.auth.PlatformTenantNamespace;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingList;
import io.fabric8.kubernetes.client.Config;
import org.junit.jupiter.api.Test;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import static org.mockito.Mockito.*;
import java.util.List;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证租户客户端继承的连接参数和凭据边界。 */
class TenantCredentialsTest {
    @Test void onlySaTokenAndTransportAreInherited() {
        Config admin = Config.empty();
        admin.setMasterUrl("https://cluster.example");
        admin.setCaCertData("ca");
        admin.setClientCertData("certificate");
        admin.setClientKeyData("key");
        admin.setUsername("administrator");
        admin.setPassword("admin-password");
        admin.setOauthToken("admin-token");
        Config tenant = KubernetesClientFactory.tenantConfig(admin, "tenant-token");
        assertThat(tenant.getMasterUrl()).isEqualTo(admin.getMasterUrl());
        assertThat(tenant.getCaCertData()).isEqualTo("ca");
        assertThat(tenant.getOauthToken()).isEqualTo("tenant-token");
        assertThat(tenant.getUsername()).isNull();
        assertThat(tenant.getPassword()).isNull();
        assertThat(tenant.getClientCertData()).isNull();
        assertThat(tenant.getClientKeyData()).isNull();
    }

    @Test void onlyAnUnchangedActiveAllocationCanBeRepaired() {
        PlatformTenantNamespace a = new PlatformTenantNamespace();
        a.setId("a");
        a.setNamespaceUid("uid");
        a.setRoleTemplateId("role");
        a.setLifecycle("ACTIVE");
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, a, "uid")).isTrue();
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, null, "uid")).isFalse();
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, a, "rebuilt")).isFalse();
        a.setLifecycle("EXPIRED");
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, a, "uid")).isFalse();
        RoleBinding other =
                new RoleBindingBuilder().withNewRoleRef().withKind("ClusterRole").withName("unrelated").endRoleRef().build();
        assertThat(KubernetesClientFactory.matchesBinding(other, "sa", "expected")).isFalse();
    }

    @Test void onlyRepairsStillActiveSpaceOnClientRebuild() {
        KubernetesClientFactory factory = new KubernetesClientFactory();
        PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
        PlatformRbacTemplateMapper templates = mock(PlatformRbacTemplateMapper.class);
        ReflectionTestUtils.setField(factory, "tenantNamespaceMapper", allocations);
        ReflectionTestUtils.setField(factory, "templateMapper", templates);
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("t");
        tenant.setServiceAccount("demo");
        PlatformTenantNamespace active = allocation("active");
        PlatformTenantNamespace expired = allocation("expired");
        when(allocations.listByTenant("t")).thenReturn(List.of(expired, active));
        when(allocations.selectByTenantClusterNs("t","c","active")).thenReturn(active);
        PlatformRbacTemplate template = new PlatformRbacTemplate();
        template.setName("default");
        when(templates.selectByPrimaryKey("role")).thenReturn(template);
        KubernetesClient admin = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        Resource namespace = mock(Resource.class);
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces = admin.namespaces();
        doReturn(namespace).when(namespaces).withName("active");
        when(namespace.get()).thenReturn(
                new NamespaceBuilder().withNewMetadata().withUid("uid").endMetadata().build());
        MixedOperation<RoleBinding, RoleBindingList, Resource<RoleBinding>> bindings = admin.rbac().roleBindings();
        NonNamespaceOperation scoped = mock(NonNamespaceOperation.class);
        doReturn(scoped).when(bindings).inNamespace("active");
        when(scoped.withName("tn-demo")).thenReturn(mock(Resource.class));
        doReturn(mock(Resource.class)).when(bindings).resource(any(RoleBinding.class));
        factory.ensureRoleBindings(admin, "c", tenant);
        verify(admin.namespaces(), never()).withName("expired");
        ArgumentCaptor<RoleBinding> binding = ArgumentCaptor.forClass(RoleBinding.class);
        verify(bindings).resource(binding.capture());
        assertThat(binding.getValue().getMetadata().getNamespace()).isEqualTo("active");
        assertThat(binding.getValue().getSubjects().getFirst().getName()).isEqualTo("tn-demo");
    }

    private PlatformTenantNamespace allocation(String name) {
        PlatformTenantNamespace a = new PlatformTenantNamespace();
        a.setId(name);
        a.setTenantId("t");
        a.setClusterId("c");
        a.setNamespace(name);
        a.setNamespaceUid("uid");
        a.setRoleTemplateId("role");
        a.setLifecycle("ACTIVE");
        return a;
    }

    /** 首个命名空间查询失败仍检查后续分配，创建前读到已撤销的分配时不下发授权。 */
    @Test
    void failedLookupDoesNotHideAnotherAllocationRevokedBeforeCreation() {
        KubernetesClientFactory factory = new KubernetesClientFactory();
        PlatformTenantNamespaceMapper allocations = mock();
        PlatformRbacTemplateMapper templates = mock();
        ReflectionTestUtils.setField(factory, "tenantNamespaceMapper", allocations);
        ReflectionTestUtils.setField(factory, "templateMapper", templates);
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("t");
        tenant.setServiceAccount("demo");
        PlatformTenantNamespace active = allocation("active");
        when(allocations.listByTenant("t")).thenReturn(List.of(allocation("failed"), active));
        when(allocations.selectByTenantClusterNs("t", "c", "failed")).thenThrow(new IllegalStateException("read"));
        when(allocations.selectByTenantClusterNs("t", "c", "active")).thenReturn(active).thenReturn(null);
        PlatformRbacTemplate template = new PlatformRbacTemplate();
        template.setName("default");
        when(templates.selectByPrimaryKey("role")).thenReturn(template);
        KubernetesClient admin = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        Resource<Namespace> namespace = mock();
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces = admin.namespaces();
        doReturn(namespace).when(namespaces).withName("active");
        when(namespace.get()).thenReturn(new NamespaceBuilder().withNewMetadata().withUid("uid").endMetadata().build());
        MixedOperation<RoleBinding, RoleBindingList, Resource<RoleBinding>> bindings = admin.rbac().roleBindings();
        NonNamespaceOperation<RoleBinding, RoleBindingList, Resource<RoleBinding>> scoped = mock();
        doReturn(scoped).when(bindings).inNamespace("active");
        Resource<RoleBinding> missing = mock();
        when(scoped.withName("tn-demo")).thenReturn(missing);

        factory.ensureRoleBindings(admin, "c", tenant);

        verify(allocations, times(2)).selectByTenantClusterNs("t", "c", "active");
        verify(bindings, never()).resource(any(RoleBinding.class));
    }
}

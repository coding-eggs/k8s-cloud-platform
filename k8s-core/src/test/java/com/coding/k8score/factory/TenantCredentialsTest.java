package com.coding.k8score.factory;

import com.coding.data.models.auth.PlatformTenantNamespace;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingBuilder;
import io.fabric8.kubernetes.client.Config;
import org.junit.jupiter.api.Test;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.client.KubernetesClient;
import static org.mockito.Mockito.*;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThat;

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
        var a = new PlatformTenantNamespace();
        a.setId("a");
        a.setNamespaceUid("uid");
        a.setRoleTemplateId("role");
        a.setLifecycle("ACTIVE");
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, a, "uid")).isTrue();
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, null, "uid")).isFalse();
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, a, "rebuilt")).isFalse();
        a.setLifecycle("EXPIRED");
        assertThat(KubernetesClientFactory.sameActiveAllocation(a, a, "uid")).isFalse();
        var other = new RoleBindingBuilder().withNewRoleRef().withKind("ClusterRole").withName("unrelated").endRoleRef().build();
        assertThat(KubernetesClientFactory.matchesBinding(other, "sa", "expected")).isFalse();
    }

    @Test void onlyRepairsStillActiveSpaceOnClientRebuild() {
        var factory = new KubernetesClientFactory();
        var allocations = mock(PlatformTenantNamespaceMapper.class);
        var templates = mock(PlatformRbacTemplateMapper.class);
        ReflectionTestUtils.setField(factory, "tenantNamespaceMapper", allocations);
        ReflectionTestUtils.setField(factory, "templateMapper", templates);
        var tenant = new PlatformTenant();
        tenant.setId("t");
        tenant.setServiceAccount("demo");
        var active = allocation("active");
        var expired = allocation("expired");
        when(allocations.listByTenant("t")).thenReturn(java.util.List.of(expired, active));
        when(allocations.selectByTenantClusterNs("t","c","active")).thenReturn(active);
        var template = new PlatformRbacTemplate();
        template.setName("default");
        when(templates.selectByPrimaryKey("role")).thenReturn(template);
        var admin = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        var namespace = mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        var namespaces = admin.namespaces();
        doReturn(namespace).when(namespaces).withName("active");
        when(namespace.get()).thenReturn(
                new NamespaceBuilder().withNewMetadata().withUid("uid").endMetadata().build());
        var bindings = admin.rbac().roleBindings();
        var scoped = mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        doReturn(scoped).when(bindings).inNamespace("active");
        when(scoped.withName("tn-demo")).thenReturn(mock(io.fabric8.kubernetes.client.dsl.Resource.class));
        doReturn(mock(io.fabric8.kubernetes.client.dsl.Resource.class)).when(bindings).resource(any(RoleBinding.class));
        factory.ensureRoleBindings(admin, "c", tenant);
        verify(admin.namespaces(), never()).withName("expired");
        var binding = ArgumentCaptor.forClass(RoleBinding.class);
        verify(bindings).resource(binding.capture());
        assertThat(binding.getValue().getMetadata().getNamespace()).isEqualTo("active");
        assertThat(binding.getValue().getSubjects().getFirst().getName()).isEqualTo("tn-demo");
    }

    private PlatformTenantNamespace allocation(String name) {
        var a = new PlatformTenantNamespace();
        a.setId(name);
        a.setTenantId("t");
        a.setClusterId("c");
        a.setNamespace(name);
        a.setNamespaceUid("uid");
        a.setRoleTemplateId("role");
        a.setLifecycle("ACTIVE");
        return a;
    }
}

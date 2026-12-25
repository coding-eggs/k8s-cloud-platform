package com.coding.k8sserver.app;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.services.BusinessCredentials;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.SecretList;
import io.fabric8.kubernetes.api.model.SecretListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 跨命名空间依赖的凭据副本：复制到位、清理遗留副本、不覆盖用户自建的 Secret。 */
@SuppressWarnings("unchecked")
class AppDependencySecretServiceTest {

    private AppDependencySecretService service;
    static final String TARGET = "mwdep-app1-cache-cache-credentials";

    KubernetesClientFactory clients;
    KubernetesClient client;
    MixedOperation<Secret, SecretList, Resource<Secret>> secrets;
    NonNamespaceOperation<Secret, SecretList, Resource<Secret>> sourceNs;
    NonNamespaceOperation<Secret, SecretList, Resource<Secret>> targetNs;
    FilterWatchListDeletable<Secret, SecretList, Resource<Secret>> listed;
    Resource<Secret> targetResource;
    Resource<Secret> targetExisting;
    SecretList stale = new SecretListBuilder().build();

    @BeforeEach
    void setUp() {
        clients = mock(KubernetesClientFactory.class);
        client = mock(KubernetesClient.class);
        secrets = mock(MixedOperation.class);
        sourceNs = mock(NonNamespaceOperation.class);
        targetNs = mock(NonNamespaceOperation.class);
        listed = mock(FilterWatchListDeletable.class);
        targetResource = mock(Resource.class);
        targetExisting = mock(Resource.class);
        PlatformAppDependencyMapper dependencies = mock(PlatformAppDependencyMapper.class);
        PlatformMiddlewareInstanceMapper instances = mock(PlatformMiddlewareInstanceMapper.class);
        PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setDepKey("cache");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("instance");
        when(dependencies.selectByApp("app1")).thenReturn(List.of(dep));
        PlatformMiddlewareInstance instance = new PlatformMiddlewareInstance();
        instance.setNamespace("middleware");
        instance.setName("cache");
        instance.setCode("redis");
        instance.setTenantId("tenant");
        instance.setClusterId("c1");
        when(instances.selectByPrimaryKey("instance")).thenReturn(instance);
        when(tenants.hasNamespaceAccess("tenant", "c1", "middleware")).thenReturn(true);
        service = new AppDependencySecretService(clients, dependencies, instances, tenants,
                JsonMapper.builder().build(), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
        when(clients.getTenantClient("c1", "tenant")).thenReturn(client);
        when(clients.getAdminClient("c1")).thenReturn(client);
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("middleware")).thenReturn(sourceNs);
        when(secrets.inNamespace("demo")).thenReturn(targetNs);
        when(targetNs.withLabels(any())).thenReturn(listed);
        when(listed.list()).thenReturn(stale);
        when(targetNs.resource(any())).thenReturn(targetResource);
        when(targetResource.fieldManager(any())).thenReturn(targetResource);
        when(targetResource.forceConflicts()).thenReturn(targetResource);
        when(targetNs.withName(TARGET)).thenReturn(targetExisting);
    }

    AppDependencySecretRequestDTO.Copy copy() {
        AppDependencySecretRequestDTO.Copy copy =
                AppDependencySecretRequestDTO.Copy.of("middleware", "cache-credentials", TARGET, true);
        copy.setDependencyKey("cache");
        return copy;
    }

    AppDependencySecretRequestDTO req(AppDependencySecretRequestDTO.Copy copy) {
        AppDependencySecretRequestDTO r = new AppDependencySecretRequestDTO();
        r.setClusterId("c1");
        r.setNamespace("demo");
        r.setAppId("app1");
        r.setContext(new AppExecutionContext("app1", "tenant", "c1", "demo", "id", "uid"));
        r.setCopies(copy == null ? List.of() : List.of(copy));
        return r;
    }

    void sourceSecret(String data) {
        Resource<Secret> source = mock(Resource.class);
        when(sourceNs.withName("cache-credentials")).thenReturn(source);
        when(source.get()).thenReturn(new SecretBuilder().withData(Map.of("password", data, "operator-only", "eA==")).build());
    }

    @Test
    void copiesTheSourceSecretAndDeletesStaleCopies() {
        sourceSecret("c2VjcmV0");
        String staleName = "mwdep-app1-db-old-credentials";
        Resource<Secret> staleResource = mock(Resource.class);
        when(targetNs.withName(staleName)).thenReturn(staleResource);
        when(listed.list()).thenReturn(new SecretListBuilder()
                .withItems(new SecretBuilder().withNewMetadata().withName(staleName).endMetadata().build())
                .build());

        service.sync(req(copy()));

        ArgumentCaptor<Secret> target = ArgumentCaptor.forClass(Secret.class);
        verify(targetNs).resource(target.capture());
        Assertions.assertThat(target.getValue().getData()).containsOnlyKeys("password");
        verify(targetResource).serverSideApply();
        verify(staleResource).delete();
    }

    @Test
    void keepsTheCopyThatIsStillWanted() {
        sourceSecret("eA==");
        when(listed.list()).thenReturn(new SecretListBuilder()
                .withItems(new SecretBuilder().withNewMetadata().withName(TARGET).endMetadata().build())
                .build());

        service.sync(req(copy()));

        verify(targetResource).serverSideApply();
        verify(targetExisting, never()).delete();
    }

    @Test
    void missingSourceSecretFailsWhenTheDependencyIsUsed() {
        when(sourceNs.withName("cache-credentials")).thenReturn(mock(Resource.class));

        assertThatThrownBy(() -> service.sync(req(copy())))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("middleware/cache-credentials");
    }

    @Test
    void missingSourceSecretIsSkippedWhenTheDependencyIsOnlyRegistered() {
        // 实例还在创建、凭据 Secret 尚未生成：这次发布没用它，不能因此挡住发布
        when(sourceNs.withName("cache-credentials")).thenReturn(mock(Resource.class));
        AppDependencySecretRequestDTO.Copy registered = copy();
        registered.setRequired(false);

        service.sync(req(registered));

        verify(targetNs, never()).resource(any(Secret.class));
    }

    @Test
    void doesNotOverwriteAUserSecretWithTheSameName() {
        sourceSecret("eA==");
        when(targetExisting.get()).thenReturn(new SecretBuilder()
                .withNewMetadata().withName(TARGET).endMetadata()
                .withData(Map.of("password", "dXNlcg==")).build());

        assertThatThrownBy(() -> service.sync(req(copy())))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("不能覆盖");
    }

    @Test
    void partialLookupPreservesOldCopiesAndIgnoresUnusedDependencies() {
        AppDependencySecretRequestDTO.Copy copy = copy();
        copy.setRequired(false);
        AppDependencySecretRequestDTO request = req(copy);
        request.setSkipPrune(true);
        service.sync(request);
        verify(secrets, never()).inNamespace("middleware");
        verify(listed, never()).list();
    }

    @Test
    void emptyCopiesOnlyPrunes() {
        service.sync(req(null));

        verify(secrets, never()).inNamespace("middleware");
        verify(listed, atLeastOnce()).list();
    }

    @Test
    void rejectsUnregisteredSourceBeforeReadingAnySecret() {
        AppDependencySecretRequestDTO.Copy copy = copy();
        copy.setSourceName("unexpected");
        assertThatThrownBy(() -> service.sync(req(copy))).hasMessageContaining("来源");
        verify(clients, never()).getAdminClient("c1");
        verify(client, never()).secrets();
    }
}

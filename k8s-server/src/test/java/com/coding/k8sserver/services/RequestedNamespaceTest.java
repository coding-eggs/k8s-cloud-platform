package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RequestedNamespaceTest {
    @SuppressWarnings("unchecked")
    private final io.fabric8.kubernetes.client.dsl.Resource<Namespace> named = mock(io.fabric8.kubernetes.client.dsl.Resource.class);
    private final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    private final KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
    private final K8sProvisioningService service = new K8sProvisioningService(factory, null, null, null, null);

    RequestedNamespaceTest() { when(factory.getAdminClient("c")).thenReturn(client); when(client.namespaces().withName("demo")).thenReturn(named); }

    private Namespace owned(String uid) {
        return new NamespaceBuilder().withNewMetadata().withName("demo").withUid(uid)
                .addToAnnotations("platform.coding/namespace-request", "request-a").endMetadata().build();
    }

    @Test void existingUnownedNamespaceCannotBeClaimed() {
        var existing = new NamespaceBuilder().withNewMetadata().withName("demo").withUid("old").endMetadata().build();
        when(named.get()).thenReturn(existing);
        assertThatThrownBy(() -> service.ensureRequestedNamespace("c","demo","request-a",null)).hasMessageContaining("不能");
        verify(client.namespaces(),never()).resource(any(Namespace.class));
    }

    @Test void resumeRequiresMatchingRequestAndOriginalUid() {
        when(named.get()).thenReturn(owned("one"));
        assertThat(service.ensureRequestedNamespace("c","demo","request-a","one")).isEqualTo("one");
        assertThatThrownBy(() -> service.ensureRequestedNamespace("c","demo","request-b","one")).hasMessageContaining("不能");
        assertThatThrownBy(() -> service.ensureRequestedNamespace("c","demo","request-a","old")).hasMessageContaining("重建");
        when(named.get()).thenReturn(null);
        assertThatThrownBy(() -> service.ensureRequestedNamespace("c","demo","request-a","old")).hasMessageContaining("不存在");
    }

    @Test void createSetsOwnershipOnTheInitialWrite() {
        when(named.get()).thenReturn(null);
        when(client.namespaces().resource(any(Namespace.class))).thenReturn(named);
        when(named.create()).thenReturn(owned("one"));
        assertThat(service.ensureRequestedNamespace("c","demo","request-a",null)).isEqualTo("one");
        var actual = ArgumentCaptor.forClass(Namespace.class);
        verify(client.namespaces()).resource(actual.capture());
        assertThat(actual.getValue().getMetadata().getAnnotations()).containsEntry("platform.coding/namespace-request","request-a");
    }

    @Test void stoppedSpacePreviewShowsControllersWithoutPods() {
        when(named.get()).thenReturn(owned("uid"));
        var apps = client.apps();
        var batch = client.batch().v1();
        stubList(client.persistentVolumeClaims(), new io.fabric8.kubernetes.api.model.PersistentVolumeClaimList());
        stubList(client.pods(), new io.fabric8.kubernetes.api.model.PodList());
        stubList(apps.deployments(), new io.fabric8.kubernetes.api.model.apps.DeploymentListBuilder()
                .addNewItem().withNewMetadata().withName("web").endMetadata().endItem().build());
        stubList(apps.statefulSets(), new io.fabric8.kubernetes.api.model.apps.StatefulSetList());
        stubList(apps.daemonSets(), new io.fabric8.kubernetes.api.model.apps.DaemonSetList());
        stubList(batch.cronjobs(), new io.fabric8.kubernetes.api.model.batch.v1.CronJobList());
        stubList(batch.jobs(), new io.fabric8.kubernetes.api.model.batch.v1.JobList());
        stubList(client.services(), new io.fabric8.kubernetes.api.model.ServiceList());
        stubList(client.rbac().roleBindings(), new io.fabric8.kubernetes.api.model.rbac.RoleBindingList());
        stubList(client.network().v1().ingresses(), new io.fabric8.kubernetes.api.model.networking.v1.IngressList());
        var impact = service.recoveryPreview("c", "demo");
        assertThat(impact.pods()).isZero();
        assertThat(impact.workloads()).containsExactly("Deployment/web");
        when(named.get()).thenReturn(owned("original"), owned("replacement"));
        assertThatThrownBy(() -> service.recoveryPreview("c", "demo")).hasMessageContaining("预览期间");
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    private void stubList(io.fabric8.kubernetes.client.dsl.MixedOperation op, Object list) {
        var scoped = mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        doReturn(scoped).when(op).inNamespace("demo");
        doReturn(list).when(scoped).list();
    }
}

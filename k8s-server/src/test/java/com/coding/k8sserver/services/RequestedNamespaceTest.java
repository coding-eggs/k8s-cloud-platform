package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimList;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.ServiceList;
import io.fabric8.kubernetes.api.model.apps.DaemonSetList;
import io.fabric8.kubernetes.api.model.apps.DeploymentListBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSetList;
import io.fabric8.kubernetes.api.model.batch.v1.CronJobList;
import io.fabric8.kubernetes.api.model.batch.v1.JobList;
import io.fabric8.kubernetes.api.model.networking.v1.IngressList;
import io.fabric8.kubernetes.api.model.rbac.RoleBindingList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.V1BatchAPIGroupDSL;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证申请的命名空间与已有集群资源的匹配条件。 */
class RequestedNamespaceTest {
    @SuppressWarnings("unchecked")
    private final Resource<Namespace> named = mock(Resource.class);
    private final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    private final KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
    private final K8sProvisioningService service = new K8sProvisioningService(factory, null, null, null, null);

    RequestedNamespaceTest() { when(factory.getAdminClient("c")).thenReturn(client); when(client.namespaces().withName("demo")).thenReturn(named); }

    private Namespace owned(String uid) {
        return new NamespaceBuilder().withNewMetadata().withName("demo").withUid(uid)
                .addToAnnotations("platform.coding/namespace-request", "request-a").endMetadata().build();
    }

    @Test void existingUnownedNamespaceCannotBeClaimed() {
        Namespace existing =
                new NamespaceBuilder().withNewMetadata().withName("demo").withUid("old").endMetadata().build();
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
        ArgumentCaptor<Namespace> actual = ArgumentCaptor.forClass(Namespace.class);
        verify(client.namespaces()).resource(actual.capture());
        assertThat(actual.getValue().getMetadata().getAnnotations()).containsEntry("platform.coding/namespace-request","request-a");
    }

    @Test void stoppedSpacePreviewShowsControllersWithoutPods() {
        when(named.get()).thenReturn(owned("uid"));
        AppsAPIGroupDSL apps = client.apps();
        V1BatchAPIGroupDSL batch = client.batch().v1();
        stubList(client.persistentVolumeClaims(), new PersistentVolumeClaimList());
        stubList(client.pods(), new PodList());
        stubList(apps.deployments(), new DeploymentListBuilder()
                .addNewItem().withNewMetadata().withName("web").endMetadata().endItem().build());
        stubList(apps.statefulSets(), new StatefulSetList());
        stubList(apps.daemonSets(), new DaemonSetList());
        stubList(batch.cronjobs(), new CronJobList());
        stubList(batch.jobs(), new JobList());
        stubList(client.services(), new ServiceList());
        stubList(client.rbac().roleBindings(), new RoleBindingList());
        stubList(client.network().v1().ingresses(), new IngressList());
        NamespaceRecoveryPreview impact = service.recoveryPreview("c", "demo");
        assertThat(impact.pods()).isZero();
        assertThat(impact.workloads()).containsExactly("Deployment/web");
        when(named.get()).thenReturn(owned("original"), owned("replacement"));
        assertThatThrownBy(() -> service.recoveryPreview("c", "demo")).hasMessageContaining("预览期间");
    }

    @SuppressWarnings({"rawtypes","unchecked"})
    private void stubList(MixedOperation op, Object list) {
        NonNamespaceOperation scoped = mock(NonNamespaceOperation.class);
        doReturn(scoped).when(op).inNamespace("demo");
        doReturn(list).when(scoped).list();
    }
}

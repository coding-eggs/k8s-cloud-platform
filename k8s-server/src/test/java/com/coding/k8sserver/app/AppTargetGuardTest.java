package com.coding.k8sserver.app;

import com.coding.common.models.app.AppExecutionContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformApplicationResourceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformApplicationResource;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AppTargetGuardTest {
    final AppExecutionContext ctx = new AppExecutionContext("app", "t", "c", "demo", "alloc", "uid");
    final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    final PlatformApplicationResourceMapper resources = mock(PlatformApplicationResourceMapper.class);
    final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    final AppTargetGuard guard = new AppTargetGuard(apps, allocations, resources, clients, access, mock(ManifestApplier.class));

    @Test void requiresBothOriginalAllocationAndLiveNamespaceUid() {
        var app = new PlatformApplication();
        app.setId("app");
        app.setClusterId("c");
        app.setTenantId("t");
        app.setNamespace("demo");
        app.setAllocationId("alloc");
        app.setNamespaceUid("uid");
        when(apps.selectById("app")).thenReturn(app);
        var allocation = new PlatformTenantNamespace();
        allocation.setId("alloc");
        allocation.setNamespaceUid("uid");
        when(allocations.selectByTenantClusterNs("t","c","demo")).thenReturn(allocation);
        var admin = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        var tenant = mock(KubernetesClient.class);
        when(clients.getAdminClient("c")).thenReturn(admin);
        when(clients.getTenantClient("c","t")).thenReturn(tenant);
        var namespace = mock(Resource.class);
        var namespaces = admin.namespaces();
        doReturn(namespace).when(namespaces).withName("demo");
        when(namespace.get()).thenReturn(
                new NamespaceBuilder().withNewMetadata().withUid("uid").endMetadata().build(),
                new NamespaceBuilder().withNewMetadata().withUid("new").endMetadata().build());
        assertThat(guard.client(ctx, "c")).isSameAs(tenant);
        verify(access).assertTenantOrPlatform("t");
        assertThatThrownBy(() -> guard.client(ctx, "c")).hasMessageContaining("重建");
        allocation.setId("new");
        assertThatThrownBy(() -> guard.client(ctx, "c")).hasMessageContaining("分配");
        app.setTenantId("other");
        allocation.setId("alloc");
        assertThatThrownBy(() -> guard.client(ctx, "c")).hasMessageContaining("分配");
        verify(clients, times(1)).getTenantClient("c","t");
    }

    @Test void rejectsForeignNamespaceInfrastructureAndWrongApiGroup() {
        AppTargetGuard.validate(ctx, "demo", "autoscaling/v2", "HorizontalPodAutoscaler", "hpa");
        assertThatThrownBy(() -> AppTargetGuard.validate(ctx,"other","v1","Service","svc")).hasMessageContaining("空间");
        assertThatThrownBy(() -> AppTargetGuard.validate(ctx,"demo","gateway.networking.k8s.io/v1","ListenerSet","l"))
                .hasMessageContaining("非授权");
        assertThatThrownBy(() -> AppTargetGuard.validate(ctx,"demo","other/v1","Deployment","d")).hasMessageContaining("非授权");
        verifyNoInteractions(clients);
    }

    @Test void previewAllowsNewObjectsWithoutWritingRowsButNeverAdoptsUnknownOnes() {
        var manifests = mock(ManifestApplier.class);
        var targets = new AppTargetGuard(apps, allocations, resources, clients, access, manifests);
        var client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        String manifest = "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: config, namespace: demo, labels: {platform.coding/app: app}}";
        var live = ManifestApplier.parse(manifest).getFirst();
        live.getMetadata().setUid("known");
        when(client.resource(any(GenericKubernetesResource.class)).get())
                .thenReturn(null, live);
        when(manifests.preview(client, manifest, "demo")).thenReturn(new HelmResult(true, 0, ""));
        targets.preflight(client, ctx, manifest, true);
        assertThatThrownBy(() -> targets.preflight(client, ctx, manifest, true)).hasMessageContaining("台账");
        verify(manifests).preview(client, manifest, "demo");
        verifyNoMoreInteractions(manifests);
        verify(resources, times(2)).selectByApp("app");
        verifyNoMoreInteractions(resources);
    }

    @Test void pendingRevisionMustNotHidePriorUid() {
        var previous = row(1, "known");
        when(resources.selectByApp("app")).thenReturn(List.of(previous, row(2,null)));
        var client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        String manifest = """
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: config
                  namespace: demo
                  labels: {platform.coding/app: app}
                """;
        var live = ManifestApplier.parse(manifest).getFirst();
        live.getMetadata().setUid("replacement");
        when(client.resource(any(GenericKubernetesResource.class)).get()).thenReturn(live);
        assertThatThrownBy(() -> guard.preflight(client, ctx, manifest)).hasMessageContaining("同名对象");
        assertThatThrownBy(() -> guard.retainedRefs(client, ctx, manifest)).hasMessageContaining("同名对象");
        live.getMetadata().setUid("known");
        assertThat(guard.retainedRefs(client, ctx, manifest).getFirst().getObjectUid()).isEqualTo("known");
    }

    private static PlatformApplicationResource row(int revision, String uid) {
        var row = new PlatformApplicationResource();
        row.setNamespace("demo");
        row.setName("config");
        row.setApiVersion("v1");
        row.setKind("ConfigMap");
        row.setRevision(revision);
        row.setObjectUid(uid);
        return row;
    }
}

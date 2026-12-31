package com.coding.k8sserver.app;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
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
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证原始分配记录和实际目标的双重核对。 */
class AppTargetGuardTest {
    final AppExecutionContext ctx = new AppExecutionContext("app", "t", "c", "demo", "alloc", "uid");
    final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    final PlatformApplicationResourceMapper resources = mock(PlatformApplicationResourceMapper.class);
    final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    final AppTargetGuard guard = new AppTargetGuard(apps, allocations, resources, clients, access, mock(ManifestApplier.class));

    @Test void requiresBothOriginalAllocationAndLiveNamespaceUid() {
        PlatformApplication app = new PlatformApplication();
        app.setId("app");
        app.setClusterId("c");
        app.setTenantId("t");
        app.setNamespace("demo");
        app.setAllocationId("alloc");
        app.setNamespaceUid("uid");
        when(apps.selectById("app")).thenReturn(app);
        PlatformTenantNamespace allocation = new PlatformTenantNamespace();
        allocation.setId("alloc");
        allocation.setNamespaceUid("uid");
        when(allocations.selectByTenantClusterNs("t","c","demo")).thenReturn(allocation);
        KubernetesClient admin = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        KubernetesClient tenant = mock(KubernetesClient.class);
        when(clients.getAdminClient("c")).thenReturn(admin);
        when(clients.getTenantClient("c","t")).thenReturn(tenant);
        Resource namespace = mock(Resource.class);
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces = admin.namespaces();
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

    /** 应用预览和提交共用的 dry-run 失败必须保留拒绝码，不能把集群原文拼入业务消息。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void dryRunErrorHidesClusterOutput(boolean previewOnly) {
        ManifestApplier manifests = mock(ManifestApplier.class);
        AppTargetGuard targets = new AppTargetGuard(apps, allocations, resources, clients, access, manifests);
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        String manifest = "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: config, namespace: demo, labels: {platform.coding/app: app}}";
        when(client.resource(any(GenericKubernetesResource.class)).get()).thenReturn(null);
        when(resources.selectByApp("app")).thenReturn(List.of(row(1, null)));
        when(manifests.preview(client, manifest, "demo")).thenReturn(new HelmResult(false, 1, "private-dry-run"));

        assertThatThrownBy(() -> targets.preflight(client, ctx, manifest, previewOnly))
                .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE.getCode());
                    assertThat(error.getMsg()).isEqualTo("租户身份发布预检失败（退出码 1）");
                });
        verify(manifests).preview(client, manifest, "demo");
    }

    @Test void previewAllowsNewObjectsWithoutWritingRowsButNeverAdoptsUnknownOnes() {
        ManifestApplier manifests = mock(ManifestApplier.class);
        AppTargetGuard targets = new AppTargetGuard(apps, allocations, resources, clients, access, manifests);
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        String manifest = "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: config, namespace: demo, labels: {platform.coding/app: app}}";
        GenericKubernetesResource live = ManifestApplier.parse(manifest).getFirst();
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
        PlatformApplicationResource previous = row(1, "known");
        when(resources.selectByApp("app")).thenReturn(List.of(previous, row(2,null)));
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        String manifest = """
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: config
                  namespace: demo
                  labels: {platform.coding/app: app}
                """;
        GenericKubernetesResource live = ManifestApplier.parse(manifest).getFirst();
        live.getMetadata().setUid("replacement");
        when(client.resource(any(GenericKubernetesResource.class)).get()).thenReturn(live);
        assertThatThrownBy(() -> guard.preflight(client, ctx, manifest)).hasMessageContaining("同名对象");
        assertThatThrownBy(() -> guard.retainedRefs(client, ctx, manifest)).hasMessageContaining("同名对象");
        live.getMetadata().setUid("known");
        assertThat(guard.retainedRefs(client, ctx, manifest).getFirst().getObjectUid()).isEqualTo("known");
    }

    private static PlatformApplicationResource row(int revision, String uid) {
        PlatformApplicationResource row = new PlatformApplicationResource();
        row.setNamespace("demo");
        row.setName("config");
        row.setApiVersion("v1");
        row.setKind("ConfigMap");
        row.setRevision(revision);
        row.setObjectUid(uid);
        return row;
    }
}

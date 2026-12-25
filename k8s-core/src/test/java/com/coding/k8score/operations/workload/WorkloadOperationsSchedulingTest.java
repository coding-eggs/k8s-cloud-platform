package com.coding.k8score.operations.workload;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.k8score.converter.impl.workload.WorkloadConverter;
import io.fabric8.kubernetes.api.model.apps.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.*;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证创建和更新工作负载时的调度限制。 */
class WorkloadOperationsSchedulingTest {
    private final KubernetesClient client = mock();
    private final AppsAPIGroupDSL apps = mock();
    private final NonNamespaceOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> ns = mock();
    private final RollableScalableResource<Deployment> resource = mock(RETURNS_SELF);
    private final WorkloadConverter converter = mock();
    private final WorkloadOperations ops = new WorkloadOperations(client, converter);
    private final WorkloadDTO body = new WorkloadDTO();
    private final Deployment live = new DeploymentBuilder()
            .withNewMetadata().withName("web").withNamespace("team").withResourceVersion("17").endMetadata()
            .withNewSpec().withReplicas(1).withNewTemplate().withNewSpec()
            .addNewContainer().withName("app").withImage("v1").endContainer()
            .endSpec().endTemplate().endSpec().build();

    @BeforeEach
    void deployment() {
        body.setNamespace("team");
        body.setKind(WorkloadConverter.KIND_DEPLOYMENT);
        body.setName("web");
        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deployments = mock();
        when(client.apps()).thenReturn(apps);
        when(apps.deployments()).thenReturn(deployments);
        when(deployments.inNamespace("team")).thenReturn(ns);
        when(ns.withName("web")).thenReturn(resource);
        when(resource.get()).thenReturn(live);
    }

    @Test
    void createAndUpdateValidateTheConvertedTemplateWithoutAddingAffinity() {
        when(resource.get()).thenReturn(null, live);
        when(converter.convertDeployment(body)).thenAnswer(call -> new DeploymentBuilder(live).build());
        when(ns.resource(any(Deployment.class))).thenReturn(resource);
        AtomicInteger calls = new AtomicInteger();
        WorkloadOperations guarded = ops.withSchedulingGuards(spec -> {
            assertThat(spec.getContainers().getFirst().getImage()).isEqualTo("v1");
            calls.incrementAndGet();
        });
        guarded.create(body);
        guarded.update(body);
        assertThat(calls.get()).isEqualTo(2);
        ArgumentCaptor<Deployment> writes = ArgumentCaptor.forClass(Deployment.class);
        verify(ns, times(2)).resource(writes.capture());
        assertThat(writes.getAllValues()).allSatisfy(deployment ->
                assertThat(deployment.getSpec().getTemplate().getSpec().getAffinity()).isNull());
    }

    @Test
    void imageUpdateValidatesChangedTemplateBeforeWriting() {
        WorkloadOperations guarded = ops.withSchedulingGuards(spec -> {
            assertThat(spec.getContainers().get(0).getImage()).isEqualTo("v2");
            throw new IllegalArgumentException("blocked");
        });
        assertThatThrownBy(() -> guarded.updateImage("team", "web", "app", "v2")).hasMessage("blocked");
        verify(ns, never()).resource(any(Deployment.class));
    }

    @Test
    void rollbackChecksHistoricalTemplateInsteadOfCurrentOne() {
        ReplicaSet history = new ReplicaSetBuilder().withNewMetadata()
                .addToAnnotations(WorkloadOperations.REVISION_ANNOTATION, "1")
                .addNewOwnerReference().withKind("Deployment").withName("web").withController(true).endOwnerReference()
                .endMetadata().withNewSpec().withNewTemplate().withNewSpec().withNodeName("master")
                .endSpec().endTemplate().endSpec().build();
        MixedOperation<ReplicaSet, ReplicaSetList, RollableScalableResource<ReplicaSet>> sets = mock();
        NonNamespaceOperation<ReplicaSet, ReplicaSetList, RollableScalableResource<ReplicaSet>> historyNs = mock();
        when(apps.replicaSets()).thenReturn(sets);
        when(sets.inNamespace("team")).thenReturn(historyNs);
        when(historyNs.list()).thenReturn(new ReplicaSetListBuilder().withItems(history).build());
        WorkloadOperations guarded = ops.withSchedulingGuards(spec -> {
            if ("master".equals(spec.getNodeName())) {
                throw new IllegalArgumentException("blocked");
            }
        });
        assertThatThrownBy(() -> guarded.rollback("team", "web", 1)).hasMessage("blocked");
        verify(ns, never()).resource(any(Deployment.class));
    }

    @Test
    void scaleUpChecksLiveSpecButScaleDownRemainsAvailable() {
        WorkloadOperations guarded = ops.withSchedulingGuards(spec -> {
            assertThat(spec).isSameAs(live.getSpec().getTemplate().getSpec());
            throw new IllegalArgumentException("blocked");
        });
        body.setReplicas(2);
        assertThatThrownBy(() -> guarded.scale(body, ignored -> {})).hasMessage("blocked");
        verify(resource, never()).patch(any(PatchContext.class), anyString());
        body.setReplicas(0);
        when(resource.patch(any(PatchContext.class), anyString())).thenReturn(live);
        guarded.scale(body, ignored -> {});
        verify(resource).patch(any(PatchContext.class), contains("\"replicas\":0"));
    }

    @Test
    void detailExplainsLegacyScaleRestrictionWithoutMutatingLiveTemplate() {
        when(converter.revert(live)).thenReturn(body);
        WorkloadOperations guarded = ops.withSchedulingGuards(spec -> {
            assertThat(spec).isSameAs(live.getSpec().getTemplate().getSpec());
            throw new CloudPlatformException(
                    EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, "请先重新保存工作负载");
        });
        assertThat(guarded.get("team", "web").getScaleUpBlockedReason()).contains("重新保存");
        assertThat(live.getSpec().getTemplate().getSpec().getAffinity()).isNull();
        verify(resource).get();
        verifyNoMoreInteractions(resource);
    }

    @Test
    void imageUpdateComparesOriginalAndFinalTemplateBeforeApplying() {
        WorkloadOperations guarded = ops.withSchedulingGuards(spec -> {}, (old, next) -> {
            assertThat(((Deployment) old).getSpec().getTemplate().getSpec().getContainers().get(0).getImage()).isEqualTo("v1");
            assertThat(((Deployment) next).getSpec().getTemplate().getSpec().getContainers().get(0).getImage()).isEqualTo("v2");
            throw new IllegalArgumentException("no capacity");
        });
        assertThatThrownBy(() -> guarded.updateImage("team", "web", "app", "v2")).hasMessage("no capacity");
        verify(ns, never()).resource(any(Deployment.class));
    }
}

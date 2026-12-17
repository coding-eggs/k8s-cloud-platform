package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.data.mapper.k8s.GpuQuotaPolicyMapper;
import com.coding.data.models.k8s.GpuQuotaPolicy;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8score.operations.core.GpuNativeGuard;
import com.coding.k8score.operations.core.GpuNativeQuota;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.admission.v1.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class GpuQuotaWorkflowTest {
    private final KubernetesClient client = mock(RETURNS_DEEP_STUBS);
    private final KubernetesClientFactory clients = mock();
    private final GpuQuotaLedger ledger = mock();
    private final GpuQuotaPolicyMapper policies = mock();
    private final GpuQuotaWebhookRegistration webhook = mock();
    private final io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<ResourceQuota,ResourceQuotaList,
            io.fabric8.kubernetes.client.dsl.Resource<ResourceQuota>> namespaceQuotas = mock();
    private final String id = "nvidia-geforce-rtx-4090-24gb";
    private final String key = "nvidia.com/gpu";
    private final Map<String,String> selector = Map.of("nvidia.com/gpu.product","NVIDIA-GeForce-RTX-4090","nvidia.com/gpu.sharing-strategy","none");

    @BeforeEach void cluster() {
        when(clients.getAdminClient("c")).thenReturn(client);
        when(client.resourceQuotas().inNamespace("ns")).thenReturn(namespaceQuotas);
        var node = new NodeBuilder().withNewMetadata().withName("n1").withLabels(selector)
                .addToLabels("kubernetes.io/os","linux").endMetadata().withNewStatus().withNewNodeInfo()
                .withContainerRuntimeVersion("containerd://2.0").endNodeInfo()
                .addToCapacity(key,new Quantity("1")).addToAllocatable(key,new Quantity("1")).endStatus().build();
        when(client.nodes().list()).thenReturn(new NodeListBuilder().withItems(node).build());
        io.fabric8.kubernetes.client.dsl.Resource<Namespace> nsResource = mock();
        when(client.namespaces().withName("ns")).thenReturn(nsResource);
        when(nsResource.get()).thenReturn(new NamespaceBuilder().withNewMetadata()
                .withName("ns").withUid("nsuid").endMetadata().build());
    }

    private PodBuilder pod() {
        return new PodBuilder().withNewMetadata().withName("worker-ab123").withUid("pod-uid").withNamespace("ns")
                .addToLabels(GpuQuotaRules.SPEC_LABEL,id).endMetadata()
                .withNewSpec().withNodeSelector(selector).addNewContainer().withName("app")
                .withNewResources().addToLimits(key,new Quantity("1")).endResources().endContainer().endSpec();
    }

    private AdmissionRequest review(Pod pod,String operation) {
        var req = new AdmissionRequest();
        req.setUid("review-uid");
        req.setNamespace("ns");
        req.setKind(new GroupVersionKind("","Pod","v1"));
        req.setObject(pod);
        req.setName(pod.getMetadata().getName());
        req.setOperation(operation);
        return req;
    }

    @Test void directAndControllerPodsUseTheSameReservationEvenForGeneratedNames() {
        var rules = GpuQuotaRules.observe(client);
        var granted = new GpuQuotaLedger.Rule(id,key,rules.selectors(id),1,"ADMISSION");
        doAnswer(invocation -> {
            Function<List<GpuQuotaLedger.Rule>,Map<String,Long>> resolve = invocation.getArgument(7);
            assertThat(resolve.apply(List.of(granted))).containsExactlyEntriesOf(Map.of(id,1L));
            assertThatThrownBy(() -> resolve.apply(List.of())).hasMessageContaining("未获批");
            return null;
        }).when(ledger).reserve(eq("c"),eq("ns"),eq("nsuid"),eq("review-uid"),eq("worker-ab123"),eq("pod-uid"),anyBoolean(),any());
        var service = new GpuQuotaAdmissionService(clients,ledger);
        assertThat(service.admit("c",review(pod().build(),"CREATE")).getAllowed()).isTrue();
        var owned = pod().editMetadata().withGenerateName("worker-").addNewOwnerReference()
                .withKind("ReplicaSet").withName("worker").withController(true).endOwnerReference().endMetadata().build();
        var dry = review(owned,"CREATE");
        dry.setDryRun(true);
        assertThat(service.admit("c",dry).getAllowed()).isTrue();
        verify(ledger).reserve(eq("c"),eq("ns"),eq("nsuid"),eq("review-uid"),eq("worker-ab123"),eq("pod-uid"),eq(true),any());
        verify(ledger).reserve(eq("c"),eq("ns"),eq("nsuid"),eq("review-uid"),eq("worker-ab123"),eq("pod-uid"),eq(false),any());
    }

    @Test void ambiguousPlacementAndResourceChangingUpdatesAreDenied() {
        var service = new GpuQuotaAdmissionService(clients,ledger);
        var missing = pod().editSpec().withNodeSelector(Map.of()).endSpec().build();
        var denied = service.admit("c",review(missing,"CREATE"));
        assertThat(denied.getAllowed()).isFalse();
        assertThat(denied.getStatus().getMessage()).contains("nodeSelector");
        var changed = pod().build();
        changed.getSpec().getContainers().getFirst().getResources().getLimits().put(key,new Quantity("2"));
        var update = review(changed,"UPDATE");
        update.setOldObject(pod().build());
        assertThat(service.admit("c",update).getAllowed()).isFalse();
        update.setObject(pod().build());
        assertThat(service.admit("c",update).getAllowed()).isTrue();
        verifyNoInteractions(ledger);
    }

    @Test void externalTotalQuotaIsReadOnlyAndKeepsOriginalObjectIdentity() {
        var quota = new ResourceQuotaBuilder().withNewMetadata().withName("external").endMetadata()
                .withNewSpec().addToHard("requests." + key,new Quantity("5")).endSpec().build();
        when(namespaceQuotas.list()).thenReturn(new ResourceQuotaListBuilder().withItems(quota).build());
        var service = new GpuQuotaManagement(clients,ledger,policies,webhook,mock(TransactionTemplate.class));
        var view = service.read(new Query("c","ns"));
        assertThat(view.totalLimits()).containsEntry("external",5L);
        assertThat(view.rows()).singleElement().satisfies(row -> {
            assertThat(row.mode()).isEqualTo("TOTAL_ONLY");
            assertThat(row.remaining()).isNull();
        });
        var rules = GpuQuotaRules.observe(client);
        assertThatThrownBy(() -> GpuQuotaManagement.merge(List.of(),change(Map.of(id,2L),List.of()),rules,false))
                .hasMessageContaining("分项执行能力");
        verifyNoInteractions(ledger);
    }

    @Test void adminChangeIsPendingUntilResourceQuotaStatusCatchesUp() {
        var p = new GpuQuotaPolicy();
        p.setClusterId("c");
        p.setNamespaceName("ns");
        p.setNamespaceUid("nsuid");
        when(policies.lock("c","ns")).thenReturn(p);
        when(policies.find("c","ns")).thenReturn(p);
        when(policies.managed()).thenReturn(List.of(p));
        when(policies.start(eq("c"),eq("ns"),eq("nsuid"),eq(0L),anyString())).thenAnswer(call -> {
            p.setRevision(1);
            p.setDesiredJson(call.getArgument(4));
            p.setStatus("PENDING");
            return 1;
        });
        when(webhook.verified("c","ns","nsuid")).thenReturn(true);
        when(namespaceQuotas.list()).thenReturn(new ResourceQuotaListBuilder().build());
        var active = new GpuQuotaLedger.Rule(id,key,GpuQuotaRules.observe(client).selectors(id),2,"ADMISSION");
        when(ledger.list("c","ns","nsuid")).thenReturn(List.of(new GpuQuotaLedger.View(active,1)));
        var service = new GpuQuotaManagement(clients,ledger,policies,webhook,
                new TransactionTemplate(mock(org.springframework.transaction.PlatformTransactionManager.class)));
        try (var quota = mockStatic(GpuNativeQuota.class); var guard = mockStatic(GpuNativeGuard.class)) {
            var pending = service.apply(change(Map.of(id,2L),List.of()));
            assertThat(pending.state()).isEqualTo("PENDING");
            assertThat(pending.rows().getFirst().remaining()).isNull();
            verify(ledger).replace("c","ns","nsuid",List.of(active));
            var hard = Map.of("requests." + key,2L);
            quota.when(() -> GpuNativeQuota.effective(client,"ns","nsuid",hard)).thenReturn(true);
            service.retry();
            verify(webhook).reconcileGateways();
            var live = service.read(new Query("c","ns"));
            assertThat(live.revision()).isEqualTo(1);
            assertThat(live.state()).isEqualTo("EFFECTIVE");
            assertThat(live.rows().getFirst().remaining()).isEqualTo(1);
            guard.verifyNoInteractions();
            assertThatThrownBy(() -> service.apply(change(Map.of(id,3L),List.of()))).hasMessageContaining("版本");
            var disable = new Change("c","ns","nsuid",1L,null,null);
            assertThatThrownBy(() -> service.disableAdmission(disable)).hasMessageContaining("先撤销");
            verify(webhook,never()).uninstall(anyString(),anyString(),anyString());
            var stale = new Change("c","ns","other-uid",1L,Map.of(id,java.math.BigDecimal.valueOf(3)),List.of());
            assertThatThrownBy(() -> service.apply(stale)).hasMessageContaining("身份");
        }
    }

    @Test void disablingAnUnusedAdmissionRequiresTheCurrentNamespaceIdentity() {
        var policy = new GpuQuotaPolicy();
        policy.setNamespaceUid("nsuid");
        when(policies.lock("c","ns")).thenReturn(policy);
        when(namespaceQuotas.list()).thenReturn(new ResourceQuotaListBuilder().build());
        var service = new GpuQuotaManagement(clients,ledger,policies,webhook,
                new TransactionTemplate(mock(org.springframework.transaction.PlatformTransactionManager.class)));
        assertThatThrownBy(() -> service.disableAdmission(new Change("c","ns","old",0L,null,null)))
                .hasMessageContaining("身份");
        verify(webhook,never()).uninstall(anyString(),anyString(),anyString());
        var view = service.disableAdmission(new Change("c","ns","nsuid",0L,null,null));
        assertThat(view.admissionInstalled()).isFalse();
        verify(webhook).uninstall("c","ns","nsuid");
    }

    private Change change(Map<String,Long> limits,List<String> revoke) {
        var decimals = new HashMap<String,java.math.BigDecimal>();
        limits.forEach((id,value) -> decimals.put(id,java.math.BigDecimal.valueOf(value)));
        return new Change("c","ns","nsuid",0L,decimals,revoke);
    }

    @Test void settingZeroRetainsRowUntilExplicitRevocation() {
        var rules = GpuQuotaRules.observe(client);
        var fraction = new Change("c","ns","nsuid",0L,Map.of(id,new java.math.BigDecimal("1.0000000000000001")),List.of());
        assertThatThrownBy(() -> GpuQuotaManagement.merge(List.of(),fraction,rules,true)).hasMessageContaining("整数");
        var zero = GpuQuotaManagement.merge(List.of(),change(Map.of(id,0L),List.of()),rules,true);
        assertThat(zero).singleElement().satisfies(row -> assertThat(row.hard()).isZero());
        assertThat(GpuQuotaManagement.merge(zero,change(Map.of(),List.of(id)),rules,true)).isEmpty();
        assertThatThrownBy(() -> GpuQuotaManagement.merge(zero,change(Map.of(id,1L),List.of(id)),rules,true))
                .hasMessageContaining("撤销");
    }

    @Test void preservesNativeQuotaWhenWebhookUnverified() {
        var p = new GpuQuotaPolicy();
        p.setClusterId("c");
        p.setNamespaceName("ns");
        p.setNamespaceUid("nsuid");
        p.setRevision(1);
        var row = new GpuQuotaLedger.Rule(id,key,GpuQuotaRules.observe(client).selectors(id),2,"ADMISSION");
        p.setDesiredJson(tools.jackson.databind.json.JsonMapper.builder().build()
                .writeValueAsString(Map.of("nativeGuard",true,"rows",List.of(row))));
        when(policies.lock("c","ns")).thenReturn(p);
        when(policies.managed()).thenReturn(List.of(p));
        var service = new GpuQuotaManagement(clients,ledger,policies,webhook,
                new TransactionTemplate(mock(org.springframework.transaction.PlatformTransactionManager.class)));
        try (var quota = mockStatic(GpuNativeQuota.class); var guard = mockStatic(GpuNativeGuard.class)) {
            service.retry();
            service.retry();
            verify(policies,times(2)).finish(eq("c"),eq("ns"),eq("nsuid"),eq(1L),eq("PENDING"),anyString());
            quota.verifyNoInteractions();
            guard.verifyNoInteractions();
            when(webhook.verified("c","ns","nsuid")).thenReturn(true);
            service.retry();
            quota.verify(() -> GpuNativeQuota.apply(client,"ns","nsuid",Map.of("requests."+key,2L)));
        }
    }

    @Test void namedPoolsDoNotConstrainNewGrantsOrInvalidateEarlierSnapshots() {
        String pool = "platform.node-restriction.kubernetes.io/gpu-pool";
        var node = client.nodes().list().getItems().getFirst();
        node.getMetadata().getLabels().put(pool,"east");
        var other = new NodeBuilder(node).editMetadata().withName("n2").addToLabels(pool,"west").endMetadata().build();
        when(client.nodes().list()).thenReturn(new NodeListBuilder().withItems(node,other).build());
        var rules = GpuQuotaRules.observe(client);
        var merged = GpuQuotaManagement.merge(List.of(),change(Map.of(id,1L),List.of()),rules,true);
        assertThat(merged.getFirst().selectors()).containsExactly(selector);
        var snapshot = new HashMap<>(selector);
        snapshot.put(pool,"previous");
        var old = new GpuQuotaLedger.Rule(id,key,List.of(snapshot),1,"ADMISSION");
        var policy = new GpuQuotaPolicy();
        policy.setClusterId("c");
        policy.setNamespaceName("ns");
        policy.setNamespaceUid("nsuid");
        policy.setRevision(1);
        policy.setDesiredJson(tools.jackson.databind.json.JsonMapper.builder().build()
                .writeValueAsString(Map.of("nativeGuard",false,"rows",List.of(old))));
        when(policies.lock("c","ns")).thenReturn(policy);
        when(policies.managed()).thenReturn(List.of(policy));
        when(webhook.verified("c","ns","nsuid")).thenReturn(true);
        var management = new GpuQuotaManagement(clients,ledger,policies,webhook,
                new TransactionTemplate(mock(org.springframework.transaction.PlatformTransactionManager.class)));
        try (var quota = mockStatic(GpuNativeQuota.class)) {
            management.retry();
            quota.verify(() -> GpuNativeQuota.apply(client,"ns","nsuid",Map.of("requests."+key,1L)));
        }
        doAnswer(invocation -> {
            Function<List<GpuQuotaLedger.Rule>,Map<String,Long>> resolve = invocation.getArgument(7);
            assertThat(resolve.apply(List.of(old))).containsExactlyEntriesOf(Map.of(id,1L));
            var incompatible = new HashMap<>(snapshot);
            incompatible.put("nvidia.com/gpu.sharing-strategy","time-slicing");
            assertThatThrownBy(() -> resolve.apply(List.of(new GpuQuotaLedger.Rule(id,key,List.of(incompatible),1,"ADMISSION"))))
                    .hasMessageContaining("映射已变化");
            return null;
        }).when(ledger).reserve(eq("c"),eq("ns"),eq("nsuid"),eq("review-uid"),eq("worker-ab123"),eq("pod-uid"),anyBoolean(),any());
        var admission = new GpuQuotaAdmissionService(clients,ledger);
        assertThat(admission.admit("c",review(pod().build(),"CREATE")).getAllowed()).isTrue();
        verify(ledger).reserve(eq("c"),eq("ns"),eq("nsuid"),eq("review-uid"),eq("worker-ab123"),eq("pod-uid"),eq(false),any());
    }
}

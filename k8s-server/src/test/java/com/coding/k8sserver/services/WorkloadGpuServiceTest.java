package com.coding.k8sserver.services;

import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.coding.k8sserver.configs.GlobalExceptionHandler;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import org.springframework.http.MediaType;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import com.coding.common.models.k8s.dto.*;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8score.operations.workload.WorkloadOperations;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.controllers.namespace.WorkloadController;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkloadGpuServiceTest {
    private static final String SKU = "nvidia-geforce-rtx-4090-24gb", KEY = "nvidia.com/gpu";
    private static final Map<String,String> SELECTOR = Map.of("nvidia.com/gpu.product","NVIDIA-GeForce-RTX-4090",
            "nvidia.com/gpu.sharing-strategy","none");
    private final KubernetesClient client = mock(RETURNS_DEEP_STUBS);
    private final KubernetesClientFactory clients = mock();
    private final GpuQuotaManagement quotas = mock();
    private final GpuValidationWorker validations = mock();
    private final TenantSchedulingGuard scheduling = mock();
    private final WorkloadGpuService service = new WorkloadGpuService(clients,quotas,validations,scheduling);
    private final GpuNamespaceQuota.Query query = new GpuNamespaceQuota.Query("cluster","space");

    private void observe(String state) {
        var node = new NodeBuilder().withNewMetadata().withName("worker").withLabels(SELECTOR)
                .addToLabels("kubernetes.io/os","linux").endMetadata().withNewStatus().withNewNodeInfo()
                .withContainerRuntimeVersion("containerd://2.0").endNodeInfo()
                .addNewCondition().withType("Ready").withStatus("True").endCondition()
                .addToCapacity(KEY,new Quantity("1")).addToAllocatable(KEY,new Quantity("1")).endStatus().build();
        when(clients.getAdminClient("cluster")).thenReturn(client);
        when(client.nodes().list()).thenReturn(new NodeListBuilder().withNewMetadata().withResourceVersion("11")
                .endMetadata().withItems(node).build());
        var approved = new GpuNamespaceQuota.Row(SKU,KEY,"ADMISSION",2L,2L,0L,List.of(SELECTOR));
        var unapproved = new GpuNamespaceQuota.Row("A100",KEY,"ADMISSION",null,null,null,List.of(Map.of()));
        when(quotas.read(eq(query),any())).thenReturn(new GpuNamespaceQuota.View("uid",5L,state,null,true,
                List.of(approved,unapproved),Map.of()));
    }

    private WorkloadDTO workload(String id,String key, BigDecimal amount) {
        var body = new WorkloadDTO();
        body.setTenantId("tenant");
        body.setClusterId("cluster");
        body.setNamespace("space");
        var pt = new PodTemplateDTO();
        body.setPodTemplate(pt);
        pt.setLabels(id == null ? Map.of() : Map.of(GpuQuotaRules.SPEC_LABEL,id));
        var spec = new PodSpecDTO();
        pt.setSpec(spec);
        var c = new ContainerDTO();
        c.setName("train");
        var res = new ResourcesDTO();
        c.setResources(res);
        res.setLimits(Map.of(key,amount));
        spec.setContainers(List.of(c));
        spec.setNodeSelector(SELECTOR);
        return body;
    }

    @Test void optionsExposeOnlyEffectiveNamespaceApprovalsAndCurrentEvidence() {
        observe("EFFECTIVE");
        var evidence = new GpuValidationView();
        evidence.setSpecId(SKU); evidence.setNodes(List.of("worker","secret-node"));
        evidence.setStatus("PENDING"); evidence.setOfficialStatus("NOT_LISTED");
        when(validations.list("cluster",null)).thenReturn(List.of(evidence));
        var options = service.options("cluster","space");
        assertThat(options.rows()).singleElement().satisfies(r -> {
            assertThat(r.specId()).isEqualTo(SKU);
            assertThat(r.remaining()).isZero();
            assertThat(r.selectors()).containsExactly(SELECTOR);
            assertThat(r.validationStatuses()).containsExactly("PENDING");
            assertThat(r.officialStatuses()).containsExactly("NOT_LISTED");
        });
        assertThat(options.toString()).doesNotContain("secret-node","A100");
        observe("PENDING");
        assertThat(service.options("cluster","space").rows()).isEmpty();
    }

    @Test void submitAndPreviewVerifyFinalTemplateWhenCalledDirectly() {
        observe("EFFECTIVE");
        var pods = mock(io.fabric8.kubernetes.client.dsl.AnyNamespaceOperation.class);
        var podOperations = client.pods();
        doReturn(pods).when(podOperations).inAnyNamespace();
        when(pods.list()).thenReturn(new PodListBuilder().withNewMetadata().withResourceVersion("12").endMetadata().build());
        var body = workload(SKU,KEY,BigDecimal.ONE);
        var spec = body.getPodTemplate().getSpec();
        var extra = new HashMap<>(SELECTOR);
        extra.put("dedicated","future-workload");
        spec.setNodeSelector(extra);
        service.validate(body,"cluster");
        verifyNoInteractions(scheduling);
        var result = service.preview(body);
        verify(scheduling).enforce(eq("cluster"), any(PodSpec.class));
        assertThat(result.candidates()).isZero();
        assertThat(result.notes()).anyMatch(n -> n.contains("剩余额度不足"));
        spec.setNodeSelector(Map.of());
        assertThatThrownBy(() -> service.validate(body,"cluster")).hasMessageContaining("nodeSelector");
        spec.setNodeSelector(SELECTOR);
        spec.setNodeName("missing");
        assertThatThrownBy(() -> service.validate(body,"cluster")).hasMessageContaining("调度器");
        assertThat(service.preview(body).directBindingError()).contains("无法核验");
        assertThatThrownBy(() -> service.validate(workload("A100",KEY,BigDecimal.ONE),"cluster")).hasMessageContaining("未获批");
        assertThatThrownBy(() -> service.validate(workload(SKU,KEY,new BigDecimal("1.5")),"cluster")).hasMessageContaining("train");
    }

    @Test void cpuOnlyHasNoClusterDirectoryDependencyAndSharedKeysRemainNative() {
        service.validate(workload(null,"cpu",BigDecimal.ONE),"cluster");
        verifyNoInteractions(clients,quotas,validations);
        observe("EFFECTIVE");
        service.validate(workload(null,"nvidia.com/gpu.shared",BigDecimal.ONE),"cluster");
        verifyNoInteractions(quotas);
        assertThatThrownBy(() -> service.validate(workload(null,KEY,BigDecimal.ONE),"cluster")).hasMessageContaining("获批");
    }

    @Test void directRawGpuChecksOnlyTheSpecifiedNodeInAMixedPool() {
        observe("EFFECTIVE");
        var whole = client.nodes().list().getItems().getFirst();
        var shared = new NodeBuilder(whole).editMetadata().withName("shared")
                .addToLabels("nvidia.com/gpu.sharing-strategy","time-slicing").endMetadata().build();
        var unknown = new NodeBuilder(whole).editMetadata().withName("unknown")
                .addToLabels("nvidia.com/gpu.sharing-strategy","unverified").endMetadata().build();
        var cpu = new NodeBuilder().withNewMetadata().withName("cpu")
                .addToLabels("nvidia.com/gpu.present","false").endMetadata().build();
        when(client.nodes().list()).thenReturn(new NodeListBuilder().withNewMetadata().withResourceVersion("13")
                .endMetadata().withItems(whole,shared,unknown,cpu).build());
        var body = workload(null,KEY,BigDecimal.ONE);
        var spec = body.getPodTemplate().getSpec();
        spec.setNodeSelector(Map.of());
        spec.setNodeName("shared");
        service.validate(body,"cluster");
        verifyNoInteractions(quotas);

        for (var name : List.of("worker","unknown")) {
            spec.setNodeName(name);
            assertThatThrownBy(() -> service.validate(body,"cluster")).hasMessageContaining("获批");
        }
        for (var name : List.of("cpu","missing")) {
            spec.setNodeName(name);
            assertThatThrownBy(() -> service.validate(body,"cluster")).hasMessageContaining("调度器");
        }
        spec.setNodeName(null);
        assertThatThrownBy(() -> service.validate(body,"cluster")).hasMessageContaining("获批");
    }

    @Test void createAndPreviewReturnTheValidationReasonInTheHttpResponse() throws Exception {
        var access = mock(ResourceAccessResolver.class);
        var gpu = mock(WorkloadGpuService.class);
        var invalid = new IllegalArgumentException("容器 train 的 GPU request 必须等于 limit");
        doThrow(invalid).when(gpu).validate(any(),eq("cluster"));
        doThrow(invalid).when(gpu).preview(any());
        var mvc = MockMvcBuilders.standaloneSetup(
                new WorkloadController(mock(KubernetesOperationsFactory.class), access, gpu, mock(TenantSchedulingGuard.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        for (var path : List.of("/workloads","/workloads/gpu-preview")) {
            mvc.perform(post(path)
                    .param("clusterId","cluster").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"clusterId\":\"cluster\",\"namespace\":\"space\"}"))
                    .andExpect(jsonPath("$.msg")
                            .value(invalid.getMessage()));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void workloadPolicyUsesAuthorizedClusterEvenWhenBodySpecifiesAnotherCluster() {
        var access = mock(ResourceAccessResolver.class);
        when(access.resolveNamespacedAccess("tenant", "cluster", "space"))
                .thenReturn(new ResourceAccessResolver.AccessContext("tenant", false));
        var factory = mock(KubernetesOperationsFactory.class);
        var ops = mock(WorkloadOperations.class);
        when(factory.getWorkloadOperation("cluster", "tenant", false)).thenReturn(ops);
        when(ops.withSchedulingGuards(any(), any())).thenReturn(ops);
        var controller = new WorkloadController(factory, access, mock(WorkloadGpuService.class), scheduling);
        var body = workload(SKU, KEY, BigDecimal.ONE);
        body.setClusterId("other-cluster");
        when(ops.create(body)).thenReturn(body);
        controller.create("tenant", "cluster", body);

        ArgumentCaptor<Consumer<PodSpec>> write = ArgumentCaptor.forClass(Consumer.class);
        ArgumentCaptor<Consumer<PodSpec>> scale = ArgumentCaptor.forClass(Consumer.class);
        verify(ops).withSchedulingGuards(write.capture(), scale.capture());
        var podSpec = new PodSpec();
        write.getValue().accept(podSpec);
        scale.getValue().accept(podSpec);
        verify(scheduling).enforce("cluster", podSpec);
        verify(scheduling).validateScale("cluster", podSpec);
    }

    @Test void namespaceAccessIsResolvedBeforeClusterReads() {
        var access = mock(ResourceAccessResolver.class);
        var gpu = mock(WorkloadGpuService.class);
        var controller = new WorkloadController(mock(KubernetesOperationsFactory.class), access, gpu, mock(TenantSchedulingGuard.class));
        doThrow(new IllegalArgumentException("denied")).when(access).resolveNamespacedAccess("tenant","cluster","space");
        var body = workload(SKU,KEY,BigDecimal.ONE);
        assertThatThrownBy(() -> controller.gpuPreview(body)).hasMessage("denied");
        assertThatThrownBy(() -> controller.gpuOptions(body)).hasMessage("denied");
        verifyNoInteractions(gpu);
    }
}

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
import io.fabric8.kubernetes.api.model.apps.*;
import com.coding.k8score.converter.impl.workload.WorkloadConverter;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkloadGpuServiceTest {
    private static final String SKU = "nvidia-geforce-rtx-4090-24gb", KEY = "deviceclass.resource.kubernetes.io/"+SKU;
    private static final Map<String,String> SELECTOR = Map.of("nvidia.com/gpu.product","NVIDIA-GeForce-RTX-4090",
            "nvidia.com/gpu.sharing-strategy","none");
    private final KubernetesClient client = mock(RETURNS_DEEP_STUBS);
    private final KubernetesClientFactory clients = mock();
    private final GpuQuotaManagement quotas = mock();
    private final GpuValidationWorker validations = mock();
    private final TenantSchedulingGuard scheduling = mock();
    private final WorkloadGpuService service = new WorkloadGpuService(clients,quotas,validations,scheduling,new GpuReadSnapshots());
    private final GpuNamespaceQuota.Query query = new GpuNamespaceQuota.Query("cluster","space");

    private void observe(String state) {
        var node = new NodeBuilder().withNewMetadata().withName("worker").withLabels(SELECTOR)
                .addToLabels("kubernetes.io/os","linux").endMetadata().withNewStatus().withNewNodeInfo()
                .withContainerRuntimeVersion("containerd://2.0").endNodeInfo()
                .addNewCondition().withType("Ready").withStatus("True").endCondition()
                .endStatus().build();
        when(clients.getAdminClient("cluster")).thenReturn(client);
        when(client.nodes().list()).thenReturn(new NodeListBuilder().withNewMetadata().withResourceVersion("11")
                .endMetadata().withItems(node).build());
        var slice = new GenericKubernetesResourceBuilder().withNewMetadata().withName("worker").endMetadata().build();
        slice.setAdditionalProperty("spec", Map.of("nodeName","worker","driver","gpu.nvidia.com",
                "pool", Map.of("name","worker","generation",1,"resourceSliceCount",1),
                "devices",List.of(Map.of("name","gpu-0","attributes", Map.of(
                        "productName",Map.of("string","NVIDIA-GeForce-RTX-4090"), "type",Map.of("string","gpu")),
                        "capacity",Map.of("memory",Map.of("value","24Gi"))))));
        var slices = new GenericKubernetesResourceList();
        slices.setItems(List.of(slice));
        when(client.genericKubernetesResources(any(io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext.class)).list()).thenReturn(slices);
        var approved = new GpuNamespaceQuota.Row(SKU,KEY,"DRA",2L,2L,0L);
        var unapproved = new GpuNamespaceQuota.Row("A100","deviceclass.resource.kubernetes.io/a100","DRA",null,null,null);
        when(quotas.read(eq(query),any())).thenReturn(new GpuNamespaceQuota.View("uid",5L,state,null,
                List.of(approved,unapproved)));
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
        when(validations.recent("cluster")).thenReturn(List.of(evidence));
        var options = service.options("cluster","space");
        assertThat(options.rows()).singleElement().satisfies(r -> {
            assertThat(r.specId()).isEqualTo(SKU);
            assertThat(r.remaining()).isZero();
            assertThat(r.resourceKey()).isEqualTo(KEY);
            assertThat(r.validationStatuses()).containsExactly("PENDING");
            assertThat(r.officialStatuses()).containsExactly("NOT_LISTED");
        });
        assertThat(options.toString()).doesNotContain("secret-node","A100");
        observe("PENDING");
        assertThat(service.options("cluster","space").rows()).isEmpty();
    }

    @Test void aQuotaWithoutCurrentDraSupplyDoesNotEnableThePickerOrDirectSubmission() {
        observe("EFFECTIVE");
        var retired = new GpuNamespaceQuota.Row(SKU,KEY,"UNAVAILABLE",2L,0L,2L,0L);
        when(quotas.read(eq(query),any())).thenReturn(new GpuNamespaceQuota.View("uid",5L,"EFFECTIVE",null,List.of(retired)));

        var options = service.options("cluster","space");
        assertThat(options.rows()).isEmpty();
        assertThat(options.warnings()).singleElement().asString().contains(SKU, "DRA");
        assertThatThrownBy(() -> service.validate(workload(SKU,KEY,BigDecimal.ONE),"cluster"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("暂无节点");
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
        service.preview(body);
        verify(pods, times(1)).list();
        assertThat(result.notes()).anyMatch(n -> n.contains("剩余额度不足"));
        spec.setNodeSelector(Map.of());
        service.validate(body,"cluster");
        spec.setNodeSelector(SELECTOR);
        spec.setNodeName("missing");
        assertThatThrownBy(() -> service.validate(body,"cluster")).hasMessageContaining("调度器");
        assertThat(service.preview(body).directBindingError()).contains("无法核验");
        assertThatThrownBy(() -> service.validate(workload("A100",KEY,BigDecimal.ONE),"cluster")).hasMessageContaining("未获批");
        assertThatThrownBy(() -> service.validate(workload(SKU,KEY,new BigDecimal("1.5")),"cluster")).hasMessageContaining("train");
    }

    @Test void cpuOnlyHasNoClusterDirectoryDependencyAndGpuNeedsApproval() {
        service.validate(workload(null,"cpu",BigDecimal.ONE),"cluster");
        verifyNoInteractions(clients,quotas,validations);
        observe("EFFECTIVE");
        assertThatThrownBy(() -> service.validate(workload(null,KEY,BigDecimal.ONE),"cluster")).hasMessageContaining("获批");
    }

    @Test void createAndPreviewReturnTheValidationReasonInTheHttpResponse() throws Exception {
        var access = mock(ResourceAccessResolver.class);
        var gpu = mock(WorkloadGpuService.class);
        when(access.resolveNamespacedAccess(null, "cluster", "space"))
                .thenReturn(new ResourceAccessResolver.AccessContext(null, true));
        var invalid = new IllegalArgumentException("容器 train 的 GPU request 必须等于 limit");
        doThrow(invalid).when(gpu).validate(any(),eq("cluster"));
        doThrow(invalid).when(gpu).preview(any());
        var mvc = MockMvcBuilders.standaloneSetup(
                new WorkloadController(mock(KubernetesOperationsFactory.class), access, gpu, mock(TenantSchedulingGuard.class), org.mockito.Mockito.mock(com.coding.k8sserver.services.BusinessCredentials.class, org.mockito.Mockito.RETURNS_DEEP_STUBS)))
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
    void workloadPolicyRejectsConflictingClusterAndUsesAuthorizedClusterForGuards() {
        var access = mock(ResourceAccessResolver.class);
        when(access.resolveNamespacedAccess("tenant", "cluster", "space"))
                .thenReturn(new ResourceAccessResolver.AccessContext("tenant", false));
        var factory = mock(KubernetesOperationsFactory.class);
        var ops = mock(WorkloadOperations.class);
        when(factory.getWorkloadOperation("cluster", "tenant", false)).thenReturn(ops);
        when(ops.withPodGuard(any())).thenReturn(ops);
        when(ops.withSchedulingGuards(any(), any(), any())).thenReturn(ops);
        var controller = new WorkloadController(factory, access, mock(WorkloadGpuService.class), scheduling, org.mockito.Mockito.mock(com.coding.k8sserver.services.BusinessCredentials.class, org.mockito.Mockito.RETURNS_DEEP_STUBS));
        var body = workload(SKU, KEY, BigDecimal.ONE);
        body.setClusterId("other-cluster");
        assertThatThrownBy(() -> controller.create("tenant", "cluster", body))
                .isInstanceOf(com.coding.common.exception.CloudPlatformException.class);
        org.mockito.Mockito.verifyNoInteractions(factory, ops);
        body.setClusterId("cluster");
        when(ops.create(body)).thenReturn(body);
        controller.create("tenant", "cluster", body);

        ArgumentCaptor<Consumer<PodSpec>> write = ArgumentCaptor.forClass(Consumer.class);
        ArgumentCaptor<Consumer<PodSpec>> scale = ArgumentCaptor.forClass(Consumer.class);
        verify(ops).withSchedulingGuards(write.capture(), scale.capture(), any());
        var podSpec = new PodSpec();
        write.getValue().accept(podSpec);
        scale.getValue().accept(podSpec);
        verify(scheduling).enforce("cluster", podSpec);
        verify(scheduling).validateScale("cluster", podSpec);
    }

    @Test void namespaceAccessIsResolvedBeforeClusterReads() {
        var access = mock(ResourceAccessResolver.class);
        var gpu = mock(WorkloadGpuService.class);
        var controller = new WorkloadController(mock(KubernetesOperationsFactory.class), access, gpu, mock(TenantSchedulingGuard.class), org.mockito.Mockito.mock(com.coding.k8sserver.services.BusinessCredentials.class, org.mockito.Mockito.RETURNS_DEEP_STUBS));
        doThrow(new IllegalArgumentException("denied")).when(access).resolveNamespacedAccess("tenant","cluster","space");
        var body = workload(SKU,KEY,BigDecimal.ONE);
        assertThatThrownBy(() -> controller.gpuPreview(body)).hasMessage("denied");
        assertThatThrownBy(() -> controller.gpuOptions(body)).hasMessage("denied");
        verifyNoInteractions(gpu);
    }

    @Test void onlyReadProjectionsReuseInventoryAndNeverCacheApprovedQuotas() {
        observe("EFFECTIVE");
        service.options("cluster", "space");
        service.options("cluster", "space");
        verify(client.nodes(), times(1)).list();
        verify(quotas, times(2)).read(eq(query), any());
        verify(validations, never()).list(anyString(), any());
        service.validate(workload(SKU, KEY, BigDecimal.ONE), "cluster");
        verify(client.nodes(), times(2)).list();
    }

    @Test void changingClusterOrReplacingClientDoesNotReuseOldDirectory() {
        observe("EFFECTIVE");
        var snapshots = new GpuReadSnapshots();
        var original = snapshots.catalog("cluster", client);
        assertThat(snapshots.catalog("cluster", client)).isSameAs(original);
        assertThat(snapshots.catalog("other", client)).isNotSameAs(original);
        KubernetesClient replacement = mock(RETURNS_DEEP_STUBS);
        when(replacement.nodes().list()).thenReturn(null);
        assertThatThrownBy(() -> snapshots.catalog("cluster", replacement)).hasMessageContaining("快照不完整");
        verify(replacement.nodes()).list();
    }

    private Deployment deployment(String image, int replicas) {
        var body = workload(SKU, KEY, BigDecimal.ONE);
        body.setReplicas(replicas);
        body.setName("train");
        body.getPodTemplate().getSpec().getContainers().get(0).setImage(image);
        return new DeploymentBuilder(new WorkloadConverter().convertDeployment(body))
                .withNewStatus().withAvailableReplicas(replicas).endStatus().build();
    }

    private static DeploymentStrategy rolling(String surge, String unavailable) {
        return new DeploymentStrategyBuilder().withType("RollingUpdate").withNewRollingUpdate()
                .withMaxSurge(new IntOrString(surge)).withMaxUnavailable(new IntOrString(unavailable))
                .endRollingUpdate().build();
    }

    @Test void steadyDemandIncludesReplicasAndInitPeakButNoSurgeOnCreate() {
        observe("EFFECTIVE");
        var body = workload(SKU, KEY, BigDecimal.ONE);
        body.setReplicas(2);
        service.validate(body,"cluster");
        var init = workload(SKU, KEY, BigDecimal.valueOf(2)).getPodTemplate().getSpec().getContainers().get(0);
        init.setName("setup");
        body.getPodTemplate().getSpec().setInitContainers(List.of(init));
        assertThatThrownBy(() -> service.validate(body, "cluster")).hasMessageContaining("共需 4 张");
        body.setReplicas(1);
        service.validate(body,"cluster");
    }

    @Test void savingLiveDefaultsDoesNotNeedSurgeButChangingAnnotationsDoes() {
        observe("EFFECTIVE");
        var old = deployment("v1", 2);
        var template = old.getSpec().getTemplate();
        template.getMetadata().setAnnotations(new java.util.HashMap<>());
        template.getSpec().setDnsPolicy("ClusterFirst");
        template.getSpec().setRestartPolicy("Always");
        var converter = new WorkloadConverter();
        var next = converter.convertDeployment(converter.revert(old));
        next.getSpec().setStrategy(rolling("25%", "25%"));
        service.validateUpdate("cluster", old, next);
        next.getSpec().getTemplate().getMetadata().setAnnotations(java.util.Map.of("example.com/rev", "2"));
        assertThatThrownBy(() -> service.validateUpdate("cluster", old, next)).hasMessageContaining("剩余配额不足");
    }

    @Test void replacementChecksOnlyNecessaryOverlapAndPreservesAbsoluteCounts() {
        observe("EFFECTIVE");
        var old = deployment("v1", 2);
        service.validateUpdate("cluster", old, deployment("v1", 2));
        service.validateUpdate("cluster", old, deployment("v1", 1));
        var next = deployment("v2", 2);
        assertThatThrownBy(() -> service.validateUpdate("cluster", old, next))
                .hasMessageContaining("剩余配额不足").hasMessageContaining("先释放再更新");
        next.getSpec().setStrategy(rolling("10%", "49%"));
        assertThatThrownBy(() -> service.validateUpdate("cluster", old, next)).hasMessageContaining("剩余配额不足");
        next.getSpec().setStrategy(rolling("10%", "50%"));
        service.validateUpdate("cluster", old, next);
        next.getSpec().setStrategy(new DeploymentStrategyBuilder().withType("Recreate").build());
        service.validateUpdate("cluster", old, next);
        next.getSpec().setStrategy(new DeploymentStrategyBuilder().withType("RollingUpdate")
                .withNewRollingUpdate().withMaxSurge(new IntOrString(0)).withMaxUnavailable(new IntOrString(1))
                .endRollingUpdate().build());
        var converter = new WorkloadConverter();
        var dto = converter.revert(next);
        assertThat(dto.getStrategy().getRollingUpdate().getMaxSurge()).isEqualTo("0");
        assertThat(dto.getStrategy().getRollingUpdate().getMaxUnavailable()).isEqualTo("1");
        service.validateUpdate("cluster", old, converter.convertDeployment(dto));
    }

    @Test void customOverlapChecksSupplyEvenWithSpareQuotaAndMoreThanThreeReplicas() {
        observe("EFFECTIVE");
        var row = new GpuNamespaceQuota.Row(SKU,KEY,"DRA",5L,4L,1L,4L);
        when(quotas.read(eq(query),any())).thenReturn(new GpuNamespaceQuota.View("uid",5L,"EFFECTIVE",null,List.of(row)));
        var old = deployment("v1",4);
        var next = deployment("v2",4);
        service.validateUpdate("cluster", old, next);
        next.getSpec().setStrategy(rolling("1%", "0%"));
        assertThatThrownBy(() -> service.validateUpdate("cluster",old,next)).hasMessageContaining("集群整卡总量不足");
        old.getStatus().setAvailableReplicas(3);
        service.validateUpdate("cluster",old,next);
    }

    @Test void strategyOnlyRoundTripIsNotAReplacementButNewInitImageIs() {
        observe("EFFECTIVE");
        var old = deployment("v1", 1);
        var spec = old.getSpec().getTemplate().getSpec();
        spec.setInitContainers(List.of(new ContainerBuilder().withName("setup").withImage("init:v1").build()));
        spec.getContainers().get(0).setTerminationMessagePath("/dev/termination-log");
        var converter = new WorkloadConverter();
        var next = converter.convertDeployment(converter.revert(old));
        next.getSpec().setStrategy(rolling("50%", "0%"));
        service.validateUpdate("cluster", old, next);
        next.getSpec().getTemplate().getSpec().getInitContainers().get(0).setImage("init:v2");
        assertThatThrownBy(() -> service.validateUpdate("cluster", old, next)).hasMessageContaining("剩余配额不足");
    }

    @Test void removingGpuDoesNotReadGpuInventory() {
        var next = deployment("v2",1);
        next.getSpec().getTemplate().getMetadata().getLabels().remove(GpuQuotaRules.SPEC_LABEL);
        next.getSpec().getTemplate().getSpec().getContainers().get(0).setResources(null);
        service.validateUpdate("cluster", deployment("v1",1), next);
        verifyNoInteractions(clients, quotas, validations);
    }
}

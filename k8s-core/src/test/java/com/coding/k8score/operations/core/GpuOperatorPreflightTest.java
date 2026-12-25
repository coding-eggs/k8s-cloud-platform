package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.dto.NodeTaintDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.*;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReview;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReviewBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.AnyNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class GpuOperatorPreflightTest {
    private static final String NS = "gpu-operator";
    private static final String RELEASE = "platform-gpu-operator";
    private static final String IMAGE = "nvcr.io/nvidia/gpu-operator:v26.7.3";
    private final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    private final CoreV1NodeOperations nodes = mock(CoreV1NodeOperations.class);

    @BeforeEach
    @SuppressWarnings("rawtypes")
    void fabric8Operations() {
        for (var mixed : List.of(client.apps().deployments(), client.apps().daemonSets(), client.pods())) {
            doReturn(mock(AnyNamespaceOperation.class)).when(mixed).inAnyNamespace();
        }
        var secrets = mock(NonNamespaceOperation.class);
        var mixedSecrets = client.secrets();
        doReturn(secrets).when(mixedSecrets).inNamespace(NS);
        doReturn(secrets).when(secrets).withLabels(Map.of("owner", "helm", "name", RELEASE));
        var namespace = mock(Resource.class);
        var namespaces = client.namespaces();
        doReturn(namespace).when(namespaces).withName(NS);
        var reviews = client.authorization().v1().selfSubjectAccessReview();
        when(reviews.create(any())).thenReturn(new SelfSubjectAccessReviewBuilder()
                .withNewStatus().withAllowed(true).endStatus().build());
    }

    private ObjectMetaBuilder metadata(String ns, String name) {
        return new ObjectMetaBuilder().withNamespace(ns).withName(name)
                .addToLabels("app.kubernetes.io/managed-by", "Helm")
                .addToAnnotations("meta.helm.sh/release-name", RELEASE)
                .addToAnnotations("meta.helm.sh/release-namespace", NS);
    }

    private Deployment controller(String ns) {
        return new DeploymentBuilder().withMetadata(metadata(ns, "gpu-operator").withGeneration(4L).build())
                .withNewSpec().withReplicas(1).withNewTemplate().withNewSpec().addNewContainer()
                .withName("gpu-operator").withImage(IMAGE).endContainer().endSpec().endTemplate().endSpec()
                .withNewStatus().withObservedGeneration(4L).withAvailableReplicas(1).withUpdatedReplicas(1)
                .withReadyReplicas(1).endStatus().build();
    }

    private Secret revision(int version, String cluster) {
        return new SecretBuilder().withType("helm.sh/release.v1")
                .withMetadata(metadata(NS, "sh.helm.release.v1." + RELEASE + ".v" + version)
                        .addToLabels(Map.of("owner", "helm", "name", RELEASE, "version", Integer.toString(version),
                                "platform.coding/managed", "true", "platform.coding/component", NS,
                                "platform.coding/cluster", cluster)).build()).build();
    }

    private void workloads(List<Deployment> deployments, List<DaemonSet> daemonSets, List<Secret> revisions) {
        when(client.genericKubernetesResources(ArgumentMatchers.any(CustomResourceDefinitionContext.class)).list())
                .thenReturn(new GenericKubernetesResourceList());
        when(client.apps().deployments().inAnyNamespace().list()).thenReturn(new DeploymentListBuilder().withItems(deployments).build());
        when(client.apps().daemonSets().inAnyNamespace().list()).thenReturn(new DaemonSetListBuilder().withItems(daemonSets).build());
        when(client.secrets().inNamespace(NS).withLabels(Map.of("owner", "helm", "name", RELEASE)).list())
                .thenReturn(new SecretListBuilder().withItems(revisions).build());
        when(client.pods().inAnyNamespace().list()).thenReturn(new PodListBuilder().build());
        when(client.namespaces().withName(NS).get()).thenReturn(null);
    }

    @Test void platformReleaseRequiresLatestRevisionInThisCluster() {
        workloads(List.of(controller(NS)), List.of(), List.of(revision(1, "target"), revision(2, "elsewhere")));
        var result = new GpuOperatorPreflight(client, nodes).inspect("target");
        assertThat(result.getOperatorOwnership()).isEqualTo("EXTERNAL");
        assertThat(result.getReleaseOwnership()).isEqualTo("EXTERNAL");
        assertThat(result.getControllers().getFirst().getVersion()).isEqualTo("v26.7.3");
        assertThat(result.getControllers().getFirst().getReady()).isTrue();
    }

    @Test void customNamespaceControllerAndStandalonePluginProtectExistingStack() {
        var plugin = new DaemonSetBuilder().withMetadata(metadata("external", "devices").build())
                .withNewSpec().withNewTemplate().withNewSpec().addNewContainer()
                .withName("device-plugin").withImage("registry.local/dra-driver-nvidia-gpu:v0.4.0")
                .endContainer().endSpec().endTemplate().endSpec().build();
        workloads(List.of(controller("external")), List.of(plugin), List.of());
        var result = new GpuOperatorPreflight(client, nodes).inspect("target");
        assertThat(result.getOperatorOwnership()).isEqualTo("EXTERNAL");
        assertThat(result.getStandalonePlugins()).anyMatch(s -> s.contains("external/devices"));
        assertThat(result.getPluginState()).isEqualTo("EXTERNAL");
    }

    @Test void wslPluginRequiresPlatformReleaseAndMatchingHelmOwnership() {
        var ds = new DaemonSetBuilder().withMetadata(metadata(NS, "platform-wsl-dra-kubelet-plugin")
                .addToLabels("app.kubernetes.io/component", "wsl-dra").withUid("wsl-id").build())
                .withNewSpec().withNewTemplate().withNewSpec().addNewContainer().withName("gpus")
                .withImage("registry.local/platform/dra-driver-nvidia-gpu:v0.5.1-wsl.1@sha256:abc")
                .endContainer().endSpec().endTemplate().endSpec().build();
        var probe = new GpuOperatorPreflight(client, nodes);
        workloads(List.of(controller(NS)), List.of(ds), List.of(revision(1, "target")));
        var pod = new PodBuilder().withNewMetadata().withName("wsl-1").withNamespace(NS)
                .addNewOwnerReference().withKind("DaemonSet").withName(ds.getMetadata().getName())
                .withUid("wsl-id").withController(true).endOwnerReference().endMetadata()
                .withNewSpec().withNodeName("wsl").withContainers(ds.getSpec().getTemplate().getSpec().getContainers()).endSpec()
                .withNewStatus().withPhase("Running").addNewContainerStatus().withName("gpus").withReady(true)
                .withImage("registry.local/platform/dra-driver-nvidia-gpu@sha256:abc").endContainerStatus().endStatus().build();
        var node = new NodeDTO();
        node.setName("wsl");
        when(nodes.list(null, null)).thenReturn(List.of(node));
        when(client.pods().inAnyNamespace().list()).thenReturn(new PodListBuilder().withItems(pod).build());
        var current = probe.inspect("target");
        assertThat(current.getStandalonePlugins()).isEmpty();
        assertThat(current.getNodes().getFirst().getPluginVersion()).isEqualTo("v0.5.1-wsl.1");
        assertThat(probe.inspect("other").getStandalonePlugins()).isNotEmpty();
        ds.getMetadata().getAnnotations().remove("meta.helm.sh/release-name");
        workloads(List.of(controller(NS)), List.of(ds), List.of(revision(1, "target")));
        assertThat(probe.inspect("target").getStandalonePlugins()).isNotEmpty();
    }

    @Test void distinguishesBundledAndExternalNfdAndHandlesCpuOnly() {
        var nfd = new DaemonSetBuilder().withMetadata(metadata(NS, "nfd-worker").build())
                .withNewSpec().withNewTemplate().withNewSpec().addNewContainer()
                .withName("worker").withImage("registry.k8s.io/nfd/node-feature-discovery:v0.4.0")
                .endContainer().endSpec().endTemplate().endSpec().build();
        workloads(List.of(controller(NS)), List.of(nfd), List.of(revision(1, "target")));
        var probe = new GpuOperatorPreflight(client, nodes);
        var result = probe.inspect("target");
        assertThat(result.getNfdOwnership()).isEqualTo("PLATFORM");
        assertThat(result.getOperatorOwnership()).isEqualTo("PLATFORM");
        assertThat(result.getDiscoveredGpuNodes()).isZero();
        assertThat(result.getReportedGpuNodes()).isZero();
        var other = new DaemonSetBuilder(nfd).editMetadata().withNamespace("other").endMetadata().build();
        workloads(List.of(controller(NS)), List.of(nfd, other), List.of(revision(1, "target")));
        var coexist = probe.inspect("target");
        assertThat(coexist.getNfdOwnership()).isEqualTo("EXTERNAL");
        assertThat(coexist.getBundledNfdPresent()).isTrue();
    }

    @Test void readFailuresStayUnknownAndPreserveIndependentFindings() {
        workloads(List.of(), List.of(), List.of());
        when(client.apps().deployments().inAnyNamespace().list()).thenThrow(new KubernetesClientException("denied", 403, null));
        when(nodes.list(null, null)).thenThrow(new KubernetesClientException("denied", 403, null));
        when(client.namespaces().withName(NS).get()).thenReturn(new NamespaceBuilder().withNewMetadata()
                .addToLabels("pod-security.kubernetes.io/enforce", "restricted").endMetadata().build());
        var result = new GpuOperatorPreflight(client, nodes).inspect("target");
        assertThat(result.getOperatorOwnership()).isEqualTo("UNKNOWN");
        assertThat(result.getDiscoveredGpuNodes()).isNull();
        assertThat(result.getUnknownScopes()).anyMatch(s -> s.contains("deployments") && s.contains("403"));
        assertThat(result.getNamespacePolicy()).isEqualTo("RESTRICTED");
    }

    @Test void deniedRepresentativePermissionIncludesVerbAndScope() {
        workloads(List.of(), List.of(), List.of());
        var reviews = client.authorization().v1().selfSubjectAccessReview();
        when(reviews.create(any())).thenAnswer(call -> {
            var submitted = (SelfSubjectAccessReview) call.getArgument(0);
            var attr = submitted.getSpec().getResourceAttributes();
            return new SelfSubjectAccessReviewBuilder()
                    .withNewStatus().withAllowed(!"clusterroles".equals(attr.getResource()))
                    .endStatus().build();
        });
        var result = new GpuOperatorPreflight(client, nodes).inspect("target");
        assertThat(result.getPrerequisitesAccess()).isEqualTo("DENIED");
        assertThat(result.getMissingPermissions()).hasSize(2).allMatch(p -> p.contains("clusterroles"));
    }

    @Test void failedPlatformRolloutDoesNotConfuseOwnedPluginWithStandalonePlugin() {
        var controller = new DeploymentBuilder(controller(NS)).editStatus().withReadyReplicas(0).endStatus().build();
        var plugin = new DaemonSetBuilder().withMetadata(metadata(NS, "nvidia-dra-driver-daemonset")
                .withUid("dra-uid").addNewOwnerReference().withKind("GPUCluster")
                .withName("gpu-cluster").withUid("policy-uid").withApiVersion("nvidia.com/v1")
                .withController(true).endOwnerReference().build()).withNewSpec().withNewTemplate().withNewSpec()
                .addNewContainer().withName("nvidia-dra-driver-ctr").withImage("nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.1")
                .endContainer().endSpec().endTemplate().endSpec().build();
        var pod = new PodBuilder().withNewMetadata().withName("plugin-1").withNamespace(NS)
                .addNewOwnerReference().withKind("DaemonSet").withUid("dra-uid")
                .withName("nvidia-dra-driver-daemonset").withController(true).endOwnerReference().endMetadata()
                .withSpec(plugin.getSpec().getTemplate().getSpec()).build();
        workloads(List.of(controller), List.of(plugin), List.of(revision(1, "target")));
        when(client.pods().inAnyNamespace().list()).thenReturn(new PodListBuilder().withItems(pod).build());
        var result = new GpuOperatorPreflight(client, nodes).inspect("target");
        assertThat(result.getOperatorOwnership()).isEqualTo("PLATFORM");
        assertThat(result.getControllers().getFirst().getReady()).isFalse();
        assertThat(result.getPluginState()).isEqualTo("ABSENT");
    }

    @Test void marksWslDiscoveryBeforePluginReportsWithoutInventingCapacity() {
        workloads(List.of(), List.of(), List.of());
        var wsl = new CoreV1NodeConverter().revert(new NodeBuilder().withNewMetadata().withName("wsl")
                .addToLabels("feature.node.kubernetes.io/pci-10de.present", "true").endMetadata()
                .withNewStatus().withNewNodeInfo().withKernelVersion("6.18-microsoft-standard-WSL2")
                .endNodeInfo().endStatus().build());
        when(nodes.list(null, null)).thenReturn(List.of(wsl));
        var result = new GpuOperatorPreflight(client, nodes).inspect("target");
        assertThat(result.getNodes().getFirst().getWslGpuHint()).isTrue();
        assertThat(result.getNodes().getFirst().getDiscovery()).isEqualTo("PENDING");
        assertThat(result.getReportedGpuNodes()).isZero();
        wsl.setKernelVersion("6.8.0-generic");
        assertThat(NfdGpuDiscovery.wslGpuHint(wsl)).isFalse();
        wsl.getLabels().put("platform.coding.com/gpu-discovery", "wsl-dxg-manual");
        assertThat(NfdGpuDiscovery.wslGpuHint(wsl)).isTrue();
    }

    @Test void reportsNodeLevelRuntimeAndDriverEvidenceWithoutChangingOtherPools() {
        workloads(List.of(), List.of(), List.of());
        var converter = new CoreV1NodeConverter();
        NodeDTO rtx = converter.revert(new NodeBuilder().withNewMetadata().withName("rtx")
                .addToLabels("nvidia.com/gpu.product", "NVIDIA-GeForce-RTX-4090")
                .addToLabels("nvidia.com/gpu.deploy.driver", "pre-installed").endMetadata()
                .withNewStatus().withNewNodeInfo().withContainerRuntimeVersion("containerd://2.2.1")
                .endNodeInfo().addToCapacity("nvidia.com/gpu", new Quantity("2")).endStatus().build());
        NodeDTO a100 = converter.revert(new NodeBuilder().withNewMetadata().withName("a100")
                .addToLabels("nvidia.com/gpu.product", "NVIDIA-A100").endMetadata().build());
        when(nodes.list(null, null)).thenReturn(List.of(rtx, a100));
        var result = new GpuOperatorPreflight(client, nodes).inspect("target");
        assertThat(result.getDiscoveredGpuNodes()).isEqualTo(2);
        assertThat(result.getReportedGpuNodes()).isZero();
        assertThat(result.getNodes().getFirst().getDriver().getObserved()).isEqualTo("EXTERNAL");
        assertThat(result.getNodes().getFirst().getRuntime()).isEqualTo("containerd://2.2.1");
        assertThat(result.getNodes().getLast().getDriver().getObserved()).isEqualTo("UNKNOWN");
    }

    @Test void reportedDeviceSurvivesNodeOutageButAvailabilityDoesNot() {
        var node = new NodeDTO();
        node.setName("wsl");
        var gpu = new NodeGpuDTO();
        gpu.setDiscovery("REPORTED");
        var resource = new NodeGpuDTO.Resource();
        resource.setCapacity(1L);
        resource.setAllocatable(1L);
        gpu.getResources().put("rtx", resource);
        node.setGpu(gpu);
        node.setStatus("Unknown");
        var taint = new NodeTaintDTO();
        taint.setKey("node.kubernetes.io/unreachable");
        node.setTaints(List.of(taint));
        var probe = new GpuOperatorPreflightDTO();
        GpuNodeEvidence.collectNodes(probe, List.of(node), List.of(), List.of());
        assertThat(probe.getDiscoveredGpuNodes()).isOne();
        assertThat(probe.getReportedGpuNodes()).isOne();
        assertThat(probe.getAvailableGpuNodes()).isZero();
        assertThat(probe.getNodes().getFirst().getAvailability()).isEqualTo("OFFLINE");
        node.setTaints(List.of());
        node.setStatus("False");
        assertThat(GpuNodeEvidence.availability(node)).isEqualTo("NOT_READY");
        node.setStatus("True");
        node.setUnschedulable(true);
        assertThat(GpuNodeEvidence.availability(node)).isEqualTo("CORDONED");
        node.setUnschedulable(false);
        assertThat(GpuNodeEvidence.availability(node)).isEqualTo("AVAILABLE");
        resource.setAllocatable(0L);
        assertThat(GpuNodeEvidence.availability(node)).isEqualTo("NO_CAPACITY");
    }

    @Test void detectsConflictingAllocationBeforeInstallation() {
        var ds = new DaemonSetBuilder().withNewMetadata().withName("conflict").withNamespace(NS).endMetadata()
                .withNewSpec().withNewTemplate().withNewSpec().addNewContainer().withName("conflict")
                .withImage("nvcr.io/nvidia/k8s-device-plugin:v0.20.2").endContainer()
                .endSpec().endTemplate().endSpec().build();
        workloads(List.of(), List.of(ds), List.of());
        assertThat(new GpuOperatorPreflight(client,nodes).inspect("c").isAllocationConflict()).isTrue();
    }

    @Test void pluginVersionComesFromReadyNodePodEvenDuringDaemonSetUpgrade() {
        var ds = new DaemonSetBuilder().withNewMetadata().withNamespace("drivers").withName("devices")
                .withUid("plugin-set").endMetadata().withNewSpec().withNewTemplate().withNewSpec()
                .addNewContainer().withName("plugin").withImage("nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.1")
                .endContainer().endSpec().endTemplate().endSpec().build();
        workloads(List.of(), List.of(ds), List.of());
        var pod = new PodBuilder().withNewMetadata().withName("devices-a").withNamespace("drivers")
                .addNewOwnerReference().withKind("DaemonSet").withName("devices").withUid("plugin-set")
                .withController(true).endOwnerReference().endMetadata()
                .withNewSpec().withNodeName("a").addNewContainer().withName("plugin")
                .withImage("nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.0").endContainer().endSpec()
                .withNewStatus().withPhase("Running").addNewContainerStatus().withName("plugin").withReady(true)
                .withImage("nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.0").endContainerStatus().endStatus().build();
        when(client.pods().inAnyNamespace().list()).thenReturn(new PodListBuilder().withItems(pod).build());
        var node = new NodeDTO();
        node.setName("a");
        when(nodes.list(null,null)).thenReturn(List.of(node));
        assertThat(new GpuOperatorPreflight(client,nodes).inspect("c").getNodes().getFirst().getPluginVersion())
                .isEqualTo("v0.5.0");
    }
}

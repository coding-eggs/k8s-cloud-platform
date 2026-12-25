package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证租户工作负载对通配容忍和控制平面调度的限制。 */
class TenantSchedulingGuardTest {
    private final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    private final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    private final TenantSchedulingGuard guard = new TenantSchedulingGuard(access, clients);

    @Test
    void rejectsWildcardAndControlPlaneTolerationsOnTypedPodBeforeAnyNodeRequest() {
        for (String key : List.of("", "node-role.kubernetes.io/control-plane", "node-role.kubernetes.io/master")) {
            PodSpec pod = new PodSpecBuilder().addNewToleration().withKey(key).withOperator("Exists")
                    .endToleration().build();
            assertThatThrownBy(() -> guard.enforce("c1", pod))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("控制面");
        }
        verifyNoInteractions(clients);
    }

    @Test
    void untaintedNodesRemainEligibleAndGpuTolerationsArePreserved() {
        PodSpec pod = new PodSpecBuilder().addNewToleration().withKey("nvidia.com/gpu")
                .withOperator("Exists").endToleration()
                .addToNodeSelector("kubernetes.io/hostname", "master").build();
        guard.enforce("c1", pod);
        assertThat(pod.getAffinity()).isNull();
        assertThat(pod.getTolerations()).extracting(Toleration::getKey).containsExactly("nvidia.com/gpu");
        assertThat(pod.getNodeSelector()).containsEntry("kubernetes.io/hostname", "master");
        verifyNoInteractions(clients);
    }

    @Test
    void keepsEveryOrBranchAndItsFieldsAndDoesNotChangeUserInput() {
        Map<String, List<Map<String, Object>>> first =
                Map.of("matchExpressions", List.of(Map.of("key", "gpu-pool", "operator", "In", "values", List.of("a"))));
        Map<String, List<Map<String, Object>>> second =
                Map.of("matchFields", List.of(Map.of("key", "metadata.name", "operator", "In", "values", List.of("worker"))));
        List<Map<String, List<Map<String, Object>>>> branches = List.of(first, second);
        Map<String, Map<String, List<Map<String, List<Map<String, Object>>>>>> node =
                Map.of("requiredDuringSchedulingIgnoredDuringExecution", Map.of("nodeSelectorTerms", branches));
        LinkedHashMap<String, Object> fields = new LinkedHashMap<String, Object>();
        fields.put("affinity", Map.of("nodeAffinity", node, "podAntiAffinity", Map.of("original", true)));
        String before = Serialization.asYaml(fields);
        guard.validateApplication("c1", fields);
        assertThat(Serialization.asYaml(fields)).isEqualTo(before);
        verifyNoInteractions(clients);
        Map<String, Object> doc = Map.of("apiVersion", "apps/v1", "kind", "Deployment",
                "spec", Map.of("template", Map.of("spec", fields)));
        guard.validateManifest("c1", Serialization.asYaml(doc));
    }

    private Resource<Node> nodeResource(String name) {
        KubernetesClient client = mock(KubernetesClient.class);
        @SuppressWarnings("unchecked")
        NonNamespaceOperation<Node, NodeList, Resource<Node>> nodes = mock(NonNamespaceOperation.class);
        @SuppressWarnings("unchecked")
        Resource<Node> target = mock(Resource.class);
        when(clients.getAdminClient("c1")).thenReturn(client);
        when(client.nodes()).thenReturn(nodes);
        when(nodes.withName(name)).thenReturn(target);
        return target;
    }

    @Test
    void preventsDirectControlPlaneBindingButStillAllowsPinningWorkers() {
        Resource<Node> target = nodeResource("node");
        when(target.get()).thenReturn(null, new NodeBuilder().withNewMetadata().withName("node")
                        .addToLabels("node-role.kubernetes.io/control-plane", "").endMetadata().build(),
                new NodeBuilder().withNewMetadata().withName("node").endMetadata().build());
        PodSpec spec = new PodSpecBuilder().withNodeName("node").build();
        assertThatThrownBy(() -> guard.enforce("c1", spec)).hasMessageContaining("无法确认");
        assertThatThrownBy(() -> guard.enforce("c1", spec)).hasMessageContaining("控制面");
        guard.enforce("c1", spec);
        assertThat(spec.getNodeName()).isEqualTo("node");
    }

    @Test
    void oldOrImportedManifestIsCheckedForTheCurrentIdentity() {
        String doc = """
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: demo}
                spec:
                  template:
                    spec:
                      tolerations:
                        - key: node-role.kubernetes.io/master
                          operator: Exists
                """;
        assertThatThrownBy(() -> guard.validateManifest("c1", doc)).hasMessageContaining("控制面污点");
        when(access.isPlatformSide()).thenReturn(true);
        guard.validateManifest("c1", doc);
        PodSpec spec = new PodSpecBuilder().withNodeName("master").build();
        guard.enforce("c1", spec);
        assertThat(spec.getAffinity()).isNull();
        verifyNoInteractions(clients);
    }

    @Test
    void preservesExplicitExclusionsAndRejectsTaintOnlyControlPlaneBinding() {
        PodSpec pod = new PodSpecBuilder().withNewAffinity().withNewNodeAffinity()
                .withNewRequiredDuringSchedulingIgnoredDuringExecution()
                .addNewNodeSelectorTerm().addNewMatchExpression().withKey("node-role.kubernetes.io/master")
                .withOperator("DoesNotExist").endMatchExpression().endNodeSelectorTerm()
                .endRequiredDuringSchedulingIgnoredDuringExecution().endNodeAffinity().endAffinity().build();
        String original = Serialization.asYaml(pod);
        guard.enforce("c1", pod);
        assertThat(Serialization.asYaml(pod)).isEqualTo(original);
        when(nodeResource("cp").get()).thenReturn(new NodeBuilder().withNewMetadata().withName("cp")
                .endMetadata().withNewSpec().addNewTaint().withKey("node-role.kubernetes.io/master")
                .withEffect("NoSchedule").endTaint().endSpec().build());
        assertThatThrownBy(() -> guard.validateApplication("c1", Map.of("nodeName", "cp")))
                .hasMessageContaining("控制面");
        assertThatThrownBy(() -> guard.validateManifest("c1", """
                apiVersion: batch/v1
                kind: CronJob
                metadata: {name: test}
                spec: {jobTemplate: {spec: {template: {spec: {nodeName: cp}}}}}
                """)).hasMessageContaining("控制面");
    }
}

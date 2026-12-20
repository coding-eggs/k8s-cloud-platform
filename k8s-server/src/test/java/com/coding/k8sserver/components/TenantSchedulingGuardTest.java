package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.security.ControlPlaneScheduling;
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

class TenantSchedulingGuardTest {
    private final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    private final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    private final TenantSchedulingGuard guard = new TenantSchedulingGuard(access, clients);

    @Test
    void rejectsWildcardAndControlPlaneTolerationsOnTypedPodBeforeAnyNodeRequest() {
        for (String key : List.of("", "node-role.kubernetes.io/control-plane", "node-role.kubernetes.io/master")) {
            var pod = new PodSpecBuilder().addNewToleration().withKey(key).withOperator("Exists")
                    .endToleration().build();
            assertThatThrownBy(() -> guard.enforce("c1", pod))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("控制面");
        }
        verifyNoInteractions(clients);
    }

    @Test
    void untaintedControlPlanesAreExcludedWithoutLosingGpuTolerations() {
        var pod = new PodSpecBuilder().addNewToleration().withKey("nvidia.com/gpu")
                .withOperator("Exists").endToleration().build();
        assertThatThrownBy(() -> guard.validateScale("c1", pod)).hasMessageContaining("重新保存");
        guard.enforce("c1", pod);
        guard.enforce("c1", pod);
        guard.validateScale("c1", pod);
        assertThat(pod.getTolerations()).extracting(Toleration::getKey).containsExactly("nvidia.com/gpu");
        var terms = pod.getAffinity().getNodeAffinity().getRequiredDuringSchedulingIgnoredDuringExecution()
                .getNodeSelectorTerms();
        assertThat(terms).hasSize(1);
        assertThat(terms.getFirst().getMatchExpressions()).extracting(NodeSelectorRequirement::getKey)
                .containsExactlyElementsOf(ControlPlaneScheduling.ROLE_KEYS);
        assertThat(terms.getFirst().getMatchExpressions())
                .allMatch(r -> "DoesNotExist".equals(r.getOperator()));
        verifyNoInteractions(clients);
    }

    @Test
    void keepsEveryOrBranchAndItsFieldsAndDoesNotChangeUserInput() {
        var first = Map.of("matchExpressions", List.of(Map.of("key", "gpu-pool", "operator", "In", "values", List.of("a"))));
        var second = Map.of("matchFields", List.of(Map.of("key", "metadata.name", "operator", "In", "values", List.of("worker"))));
        var branches = List.of(first, second);
        var node = Map.of("requiredDuringSchedulingIgnoredDuringExecution", Map.of("nodeSelectorTerms", branches));
        var fields = new LinkedHashMap<String, Object>();
        fields.put("affinity", Map.of("nodeAffinity", node, "podAntiAffinity", Map.of("original", true)));
        guard.forApplication("c1").accept(fields);
        var constrained = fields.get("affinity");
        guard.forApplication("c1").accept(fields);
        assertThat(fields.get("affinity")).isEqualTo(constrained);
        assertThat(first.get("matchExpressions")).hasSize(1);
        var affinity = (Map<?, ?>) constrained;
        assertThat(affinity.get("podAntiAffinity")).isEqualTo(Map.of("original", true));
        var required = ((Map<?, ?>) affinity.get("nodeAffinity")).get("requiredDuringSchedulingIgnoredDuringExecution");
        var actual = (List<?>) ((Map<?, ?>) required).get("nodeSelectorTerms");
        assertThat(actual).hasSize(2);
        assertThat((List<?>) ((Map<?, ?>) actual.getFirst()).get("matchExpressions")).hasSize(3);
        assertThat(((Map<?, ?>) actual.get(1)).get("matchFields")).isEqualTo(second.get("matchFields"));
        assertThat((List<?>) ((Map<?, ?>) actual.get(1)).get("matchExpressions")).hasSize(2);
        var doc = Map.of("apiVersion", "apps/v1", "kind", "Deployment",
                "spec", Map.of("template", Map.of("spec", fields)));
        guard.validateManifest("c1", Serialization.asYaml(doc));
    }

    @Test
    void preventsDirectControlPlaneBindingButStillAllowsPinningWorkers() {
        var client = mock(KubernetesClient.class);
        @SuppressWarnings("unchecked")
        NonNamespaceOperation<Node, NodeList, Resource<Node>> nodes = mock(NonNamespaceOperation.class);
        @SuppressWarnings("unchecked")
        Resource<Node> target = mock(Resource.class);
        when(clients.getAdminClient("c1")).thenReturn(client);
        when(client.nodes()).thenReturn(nodes);
        when(nodes.withName("node")).thenReturn(target);
        when(target.get()).thenReturn(null, new NodeBuilder().withNewMetadata().withName("node")
                        .addToLabels("node-role.kubernetes.io/control-plane", "").endMetadata().build(),
                new NodeBuilder().withNewMetadata().withName("node").endMetadata().build());
        var spec = new PodSpecBuilder().withNodeName("node").build();
        assertThatThrownBy(() -> guard.enforce("c1", spec)).hasMessageContaining("无法确认");
        assertThatThrownBy(() -> guard.enforce("c1", spec)).hasMessageContaining("控制面");
        guard.enforce("c1", spec);
        assertThat(spec.getNodeName()).isEqualTo("node");
    }

    @Test
    void oldOrImportedManifestMustStillRespectTheCurrentSwitch() {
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
        when(access.allowsControlPlaneScheduling("enabled")).thenReturn(true);
        guard.validateManifest("enabled", doc);
        var spec = new PodSpecBuilder().withNodeName("master").build();
        guard.enforce("enabled", spec);
        assertThat(spec.getAffinity()).isNull();
        assertThatThrownBy(() -> guard.validateManifest("other", doc)).hasMessageContaining("控制面污点");
        verifyNoInteractions(clients);
    }
}

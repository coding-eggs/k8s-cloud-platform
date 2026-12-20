package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.k8s.dto.ComponentHealth.Target;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ComponentDiagnosticsTest {
    private static final String APPS = "/apis/apps/v1/namespaces/calico-system/";
    private static final String PODS = "/api/v1/namespaces/calico-system/pods";
    private static final String NODES = "/api/v1/nodes";
    private static final Target CALICO = new Target("calico","calico-system","daemonset","calico-node",3,4);

    private static Map<String, Object> pod(String name, String owner, String node, String failure) {
        return Map.of("metadata",Map.of("name",name, "ownerReferences", List.of(Map.of("uid",owner,"controller",true))),
                "spec", Map.of("nodeName",node),
                "status",Map.of("phase","Running","conditions",List.of(
                        Map.of("type","Ready","status","False"), Map.of("type","ContainersReady","status","True")),
                        "containerStatuses",List.of(Map.of("name","main", "state",
                                failure.isEmpty() ? Map.of() : Map.of("waiting",Map.of("reason",failure))))));
    }

    private static Map<String, Object> node(String name, String ready) {
        return Map.of("metadata", Map.of("name",name), "status",Map.of("conditions", List.of(
                Map.of("type","Ready","status",ready,"reason","Unknown".equals(ready) ? "NodeStatusUnknown" : "KubeletReady"))));
    }

    private static void calico(KubernetesApiFixture api, int ready) {
        api.get(APPS+"daemonsets/calico-node",Map.of("metadata",Map.of("uid","ds"),
                "status",Map.of("numberReady",ready,"desiredNumberScheduled",4)));
        api.get(NODES,Map.of("items",List.of(node("gpu-node1","Unknown"),node("master","True"))));
    }

    @Test
    void offlineCalicoNodeHasReadyContainersButPodReadyIsFalse() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            calico(api,3);
            api.get(PODS,Map.of("items",List.of(pod("calico-node-98pk5","ds","gpu-node1",""),
                    pod("unrelated","another","master","CrashLoopBackOff"))));
            var result = new ComponentDiagnostics(api.client).inspect(CALICO);
            assertThat(result.issues()).containsExactly(new ComponentHealth.Issue("OFFLINE", "节点 gpu-node1 离线，1 个副本未就绪"));
        }
    }

    @Test
    void simultaneousOfflineAndBrokenContainerAreBothReported() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            calico(api,2);
            api.get(PODS,Map.of("items",List.of(pod("a","ds","gpu-node1",""),
                    pod("b","ds","master","CrashLoopBackOff"))));
            var result = new ComponentDiagnostics(api.client).inspect(new Target("calico","calico-system","daemonset","calico-node",2,4));
            assertThat(result.issues()).extracting(ComponentHealth.Issue::category).containsExactlyInAnyOrder("OFFLINE","WORKLOAD");
            assertThat(result.issues().toString()).contains("gpu-node1", "Pod b", "CrashLoopBackOff");
        }
    }

    @Test
    void deploymentMatchesThroughReplicaSetAndIgnoresUnrelatedOfflineNode() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            calico(api,3);
            api.get(APPS+"deployments/typha",Map.of("metadata",Map.of("uid","deploy"),"spec",Map.of("replicas",2),
                    "status",Map.of("replicas",2,"readyReplicas",1)));
            api.get(APPS+"replicasets",Map.of("items",List.of(Map.of("metadata",Map.of("uid","rs",
                    "ownerReferences",List.of(Map.of("uid","deploy","controller",true)))))));
            api.get(PODS,Map.of("items",List.of(pod("calico","ds","gpu-node1",""),pod("typha-1","rs","master","ImagePullBackOff"))));
            var result = new ComponentDiagnostics(api.client).inspect(new Target("typha","calico-system","deployment","typha",1,2));
            assertThat(result.issues()).singleElement().satisfies(issue -> {
                assertThat(issue.category()).isEqualTo("WORKLOAD");
                assertThat(issue.message()).contains("typha-1","拉取镜像失败").doesNotContain("gpu-node1");
            });
        }
    }

    @Test
    void statefulSetOnNotReadyNodeAndMissingEvidenceAreNotCalledOffline() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            var t = new Target("store","calico-system","statefulset","store",0,1);
            api.get(APPS+"statefulsets/store",Map.of("metadata",Map.of("uid","sts"),"spec",Map.of("replicas",1),
                    "status",Map.of("replicas",1)));
            api.get(NODES,Map.of("items",List.of(node("worker","False"))));
            api.get(PODS,Map.of("items",List.of(pod("store-0","sts","worker",""))));
            assertThat(new ComponentDiagnostics(api.client).inspect(t).issues().getFirst().category()).isEqualTo("NODE");
            api.forbid(NODES);
            assertThat(new ComponentDiagnostics(api.client).inspect(t).issues().getFirst().category()).isEqualTo("UNKNOWN");
        }
    }

    @Test
    void staleSnapshotAndZeroDesiredDoNotBlameOfflineNodes() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            calico(api,4);
            var diagnostics = new ComponentDiagnostics(api.client);
            assertThat(diagnostics.inspect(CALICO).issues().getFirst().category()).isEqualTo("STALE");
            api.get(APPS+"deployments/stopped",Map.of("metadata",Map.of("uid","stopped"),"spec",Map.of("replicas",0),
                    "status",Map.of("replicas",0)));
            var target = new Target("a","calico-system","deployment","stopped",0,0);
            assertThat(diagnostics.inspect(target).issues().getFirst().message()).contains("设为 0");
        }
    }

    @Test
    void endpointRequiresPlatformScopeAndRestrictsNamespaces() {
        var factory = mock(KubernetesClientFactory.class);
        var access = mock(ResourceAccessResolver.class);
        var controller = new ComponentHealthController(factory,access,List.of("kube-system"));
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1",List.of(CALICO))))
                .hasMessageContaining("允许探测");
        verify(access).assertClusterAccess("c1");
        verifyNoInteractions(factory);
    }
}

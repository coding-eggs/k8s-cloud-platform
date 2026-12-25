package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.k8s.dto.ComponentHealth.Target;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证组件节点离线时的状态和诊断信息。 */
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
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            calico(api,3);
            api.get(PODS,Map.of("items",List.of(pod("calico-node-98pk5","ds","gpu-node1",""),
                    pod("unrelated","another","master","CrashLoopBackOff"))));
            ComponentHealth result = new ComponentDiagnostics(api.client).inspect(CALICO);
            assertThat(result.issues()).containsExactly(new ComponentHealth.Issue("OFFLINE", "节点 gpu-node1 离线，1 个副本未就绪"));
        }
    }

    @Test
    void simultaneousOfflineAndBrokenContainerAreBothReported() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            calico(api,2);
            api.get(PODS,Map.of("items",List.of(pod("a","ds","gpu-node1",""),
                    pod("b","ds","master","CrashLoopBackOff"))));
            ComponentHealth result =
                    new ComponentDiagnostics(api.client).inspect(new Target("calico","calico-system","daemonset","calico-node",2,4));
            assertThat(result.issues()).extracting(ComponentHealth.Issue::category).containsExactlyInAnyOrder("OFFLINE","WORKLOAD");
            assertThat(result.issues().toString()).contains("gpu-node1", "Pod b", "CrashLoopBackOff");
        }
    }

    @Test
    void deploymentMatchesThroughReplicaSetAndIgnoresUnrelatedOfflineNode() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            calico(api,3);
            api.get(APPS+"deployments/typha",Map.of("metadata",Map.of("uid","deploy"),"spec",Map.of("replicas",2),
                    "status",Map.of("replicas",2,"readyReplicas",1)));
            api.get(APPS+"replicasets",Map.of("items",List.of(Map.of("metadata",Map.of("uid","rs",
                    "ownerReferences",List.of(Map.of("uid","deploy","controller",true)))))));
            api.get(PODS,Map.of("items",List.of(pod("calico","ds","gpu-node1",""),pod("typha-1","rs","master","ImagePullBackOff"))));
            ComponentHealth result =
                    new ComponentDiagnostics(api.client).inspect(new Target("typha","calico-system","deployment","typha",1,2));
            assertThat(result.issues()).singleElement().satisfies(issue -> {
                assertThat(issue.category()).isEqualTo("WORKLOAD");
                assertThat(issue.message()).contains("typha-1","拉取镜像失败").doesNotContain("gpu-node1");
            });
        }
    }

    @Test
    void statefulSetOnNotReadyNodeAndMissingEvidenceAreNotCalledOffline() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            Target t = new Target("store","calico-system","statefulset","store",0,1);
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
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            calico(api,4);
            ComponentDiagnostics diagnostics = new ComponentDiagnostics(api.client);
            assertThat(diagnostics.inspect(CALICO).issues().getFirst().category()).isEqualTo("STALE");
            api.get(APPS+"deployments/stopped",Map.of("metadata",Map.of("uid","stopped"),"spec",Map.of("replicas",0),
                    "status",Map.of("replicas",0)));
            Target target = new Target("a","calico-system","deployment","stopped",0,0);
            assertThat(diagnostics.inspect(target).issues().getFirst().message()).contains("设为 0");
        }
    }

    @Test
    void liveLookupsReuseTheSameNamespaceSnapshotAndSeparateOfflineFromWorkloadFailure() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            Map<String, Map<String, ?>> failing = Map.of("metadata", Map.of("name", "agent-b", "uid", "b"),
                    "status", Map.of("numberReady", 0, "desiredNumberScheduled", 1));
            Map<String, Map<String, ?>> offline = Map.of("metadata", Map.of("name", "agent-a", "uid", "a"),
                    "status", Map.of("numberReady", 3, "desiredNumberScheduled", 4));
            Map<String, Map<String, ?>> idle = Map.of("metadata", Map.of("name", "wsl", "uid", "wsl"),
                    "status", Map.of("numberReady", 0, "desiredNumberScheduled", 0));
            api.get(APPS+"daemonsets", Map.of("items", List.of(failing, offline, idle)));
            api.get(NODES, Map.of("items",List.of(node("gpu","Unknown"),node("worker","True"))));
            api.get(PODS, Map.of("items",List.of(pod("a-pod","a","gpu",""),pod("b-pod","b","worker","ImagePullBackOff"))));
            ComponentDiagnostics diagnostics = new ComponentDiagnostics(api.client);
            Target target = new Target("example","calico-system","daemonset","agent-*",null,null);
            ComponentHealth result = diagnostics.inspect(target);
            assertThat(result.issues()).isEmpty();
            assertThat(result.workloads()).extracting(ComponentHealth.Workload::name).containsExactly("agent-a", "agent-b");
            ComponentHealth.Workload a = result.workloads().getFirst();
            assertThat(a.ready()).isEqualTo(3);
            assertThat(a.desired()).isEqualTo(4);
            assertThat(a.issues()).extracting(ComponentHealth.Issue::category).containsExactly("OFFLINE");
            assertThat(result.workloads().getLast().issues()).extracting(ComponentHealth.Issue::category).containsExactly("WORKLOAD");

            api.forbid(APPS+"daemonsets");
            Target exact = new Target("example","calico-system","daemonset","wsl",null,null);
            assertThat(diagnostics.inspect(exact).workloads()).containsExactly(
                    new ComponentHealth.Workload("wsl", "calico-system", "daemonset", 0, 0, List.of()));
            Target absent = new Target("example","calico-system","daemonset","agent",null,null);
            assertThat(diagnostics.inspect(absent).workloads()).isEmpty();
            ComponentHealth denied = new ComponentDiagnostics(api.client).inspect(target);
            assertThat(denied.workloads()).isNull();
            assertThat(denied.issues()).extracting(ComponentHealth.Issue::category).containsExactly("UNKNOWN");
        }
    }

    @Test
    void liveCoreUsesConfiguredReplicasAndReportsIncompleteRolloutsEvenWhenReady() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get(APPS+"deployments", Map.of("items",List.of(
                    Map.of("metadata",Map.of("name","dep-active", "uid","active", "generation",2), "spec",Map.of("replicas",2),
                            "status",Map.of("replicas",3, "readyReplicas",2, "updatedReplicas",1, "observedGeneration",2)),
                    Map.of("metadata",Map.of("name","dep-old", "uid","old", "generation",3), "spec",Map.of("replicas",1),
                            "status",Map.of("replicas",1, "readyReplicas",1, "updatedReplicas",1, "observedGeneration",2)),
                    Map.of("metadata",Map.of("name","dep-ready", "uid","ready", "generation",1), "spec",Map.of("replicas",1),
                            "status",Map.of("replicas",1, "readyReplicas",1, "updatedReplicas",1, "observedGeneration",1)))));
            api.get(APPS+"statefulsets",Map.of("items",List.of(
                    Map.of("metadata",Map.of("name","store", "uid","store"),"spec",Map.of("replicas",2),
                            "status",Map.of("replicas",1,"readyReplicas",1)))));
            ComponentDiagnostics diagnostics = new ComponentDiagnostics(api.client);
            List<ComponentHealth.Workload> deployments =
                    diagnostics.inspect(new Target("test","calico-system","deployment","dep-*",null,null)).workloads();
            assertThat(deployments).hasSize(3);
            assertThat(deployments.getFirst().desired()).isEqualTo(2);
            assertThat(deployments.getFirst().issues()).extracting(ComponentHealth.Issue::category).containsExactly("PENDING");
            assertThat(deployments.get(1).issues().getFirst().message()).contains("最新配置");
            assertThat(deployments.getLast().issues()).isEmpty();
            api.get(PODS,Map.of("items",List.of(pod("store-1","store","worker","ErrImagePull"))));
            api.get(NODES,Map.of("items",List.of(node("worker","True"))));
            ComponentHealth.Workload store = diagnostics.inspect(new Target("test","calico-system","statefulset","store",null,null))
                    .workloads().getFirst();
            assertThat(store.desired()).isEqualTo(2);
            assertThat(store.issues().getFirst().message()).contains("store-1", "拉取镜像失败");
        }
    }

    @Test
    void adminLiveQueriesKeepOrderLimitPrefixAndRestrictGpuNamespace() throws Exception {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        ComponentHealthController controller = new ComponentHealthController(factory,access,List.of("calico-system"));
        Target gpu = new Target("gpu-operator","gpu-operator","daemonset","platform-wsl-*",null,null);
        Target other = new Target("calico","calico-system","deployment","calico-kube-controllers",null,null);
        for (Target invalid : List.of(new Target("calico","gpu-operator","daemonset","platform-*",null,null),
                new Target("gpu-operator","gpu-operator","statefulset","platform-*",null,null),
                new Target("calico","calico-system","deployment","calico",1,null),
                new Target("calico","calico-system","deployment","calico-*",1,2),
                new Target("calico","calico-system","deployment","aa*",null,null),
                new Target("calico","calico-system","deployment","cal*ico*",null,null))) {
            assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1",List.of(gpu, invalid))))
                    .hasMessageContaining("允许探测");
        }
        assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1",Collections.nCopies(65,gpu))))
                .hasMessageContaining("允许探测");
        verifyNoInteractions(factory);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            when(factory.getAdminClient("c1")).thenReturn(api.client);
            api.get("/apis/apps/v1/namespaces/gpu-operator/daemonsets",Map.of("items",List.of()));
            api.get(APPS+"deployments",Map.of("items",List.of()));
            List<ComponentHealth> result =
                    controller.diagnose(new ComponentHealth.Query("c1",List.of(other,gpu,other))).getData();
            assertThat(result).extracting(ComponentHealth::code).containsExactly("calico","gpu-operator","calico");
            assertThat(result).allSatisfy(r -> assertThat(r.workloads()).isEmpty());
        }
    }

    @Test
    void endpointRequiresPlatformScopeAndRestrictsNamespaces() {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        ComponentHealthController controller = new ComponentHealthController(factory,access,List.of("kube-system"));
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1",List.of(CALICO))))
                .hasMessageContaining("允许探测");
        verify(access).assertClusterAccess("c1");
        verifyNoInteractions(factory);
    }
}

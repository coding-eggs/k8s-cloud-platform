package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudget;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudgetBuilder;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.EnumSet;
import java.util.List;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.Config;
import java.net.InetSocketAddress;
import java.util.concurrent.CopyOnWriteArrayList;
import java.nio.charset.StandardCharsets;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetList;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import java.io.OutputStream;
import java.util.stream.IntStream;

/** 验证节点缺失与节点上没有 Pod 两种情况的区别。 */
class DrainImpactTest {
    /** 控制器不可读和已重建都只能标记未知，不能泄露集群响应或当作零副本。 */
    @Test
    void previewKeepsIdentityFailureSeparateFromRemoteRejection() {
        KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        Pod pod = new PodBuilder().withNewMetadata().withName("web").withNamespace("shop")
                .addNewOwnerReference().withController(true).withName("api").withKind("StatefulSet")
                .withUid("original").endOwnerReference().endMetadata().build();
        NonNamespaceOperation<StatefulSet, StatefulSetList, RollableScalableResource<StatefulSet>> sets = mock();
        RollableScalableResource<StatefulSet> owner = mock();
        when(client.apps().statefulSets().inNamespace("shop")).thenReturn(sets);
        when(sets.withName("api")).thenReturn(owner);
        when(client.policy()).thenThrow(new KubernetesClientException("denied", 403, null));
        when(owner.get())
                .thenThrow(new KubernetesClientException("https://internal/secret-marker", 403, null))
                .thenReturn(null);

        NodeDrainPreviewDTO.Workload denied =
                new DrainImpact(client).preview(List.of(pod), EnumSet.noneOf(DrainOption.class))
                        .workloads().getFirst();
        assertThat(denied.readyReplicas()).isNull();
        assertThat(denied.readinessNote()).contains("控制器", "权限").doesNotContain("secret-marker");
        NodeDrainPreviewDTO.Workload replaced =
                new DrainImpact(client).preview(List.of(pod), EnumSet.noneOf(DrainOption.class))
                        .workloads().getFirst();
        assertThat(replaced.readyReplicas()).isNull();
        assertThat(replaced.readinessNote()).contains("控制器已删除或重建");
    }

    @Test
    void missingNodeIsNotAnEmptyNodeAndCannotBeDrained() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CopyOnWriteArrayList<String> calls = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.add(exchange.getRequestMethod() + " " + path);
            boolean missing = path.endsWith("/gone");
            String json = missing ? "{\"apiVersion\":\"v1\",\"kind\":\"Status\",\"code\":404,\"reason\":\"NotFound\"}"
                    : path.endsWith("/empty") ? "{\"apiVersion\":\"v1\",\"kind\":\"Node\",\"metadata\":{\"name\":\"empty\"}}"
                    : "{\"apiVersion\":\"v1\",\"kind\":\"PodList\",\"items\":[]}";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(missing ? 404 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        Config config = new ConfigBuilder().withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (KubernetesClient client = new KubernetesClientBuilder().withConfig(config).build()) {
            CoreV1NodeOperations ops = new CoreV1NodeOperations(client, new CoreV1NodeConverter());
            assertThatThrownBy(() -> ops.preview("gone", EnumSet.noneOf(DrainOption.class)))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("节点不存在");
            EnumSet<DrainOption> both = EnumSet.of(DrainOption.ALLOW_EMPTY_DIR, DrainOption.FORCE_ON_PDB);
            assertThatThrownBy(() -> ops.drain("gone", both))
                    .isInstanceOf(CloudPlatformException.class);
            assertThat(calls).containsExactly("GET /api/v1/nodes/gone", "GET /api/v1/nodes/gone");
            assertThat(ops.preview("empty", EnumSet.noneOf(DrainOption.class)).workloads()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void allReadyReplicasLocatedOnOneNodeAreGroupedTogether() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CopyOnWriteArrayList<String> requests = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(exchange.getRequestMethod() + " " + path);
            String json = path.endsWith("/statefulsets/api")
                    ? """
                      {"apiVersion":"apps/v1","kind":"StatefulSet","metadata":{"name":"api","uid":"set-uid"},"status":{"readyReplicas":3}}
                      """
                    : """
                      {"apiVersion":"policy/v1","kind":"PodDisruptionBudgetList","items":[]}
                      """;
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        Config config = new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (KubernetesClient client = new KubernetesClientBuilder().withConfig(config).build()) {
            List<Pod> pods = IntStream.range(0,3).mapToObj(i -> new PodBuilder()
                    .withNewMetadata().withName("api-" + i).withNamespace("shop").addNewOwnerReference()
                    .withKind("StatefulSet").withName("api").withUid("set-uid").withController(true)
                    .endOwnerReference().endMetadata().withNewStatus().withPhase("Running")
                    .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build()).toList();
            List<NodeDrainPreviewDTO.Workload> groups =
                    new DrainImpact(client).preview(pods, EnumSet.noneOf(DrainOption.class)).workloads();
            assertThat(groups).singleElement().satisfies(w -> {
                assertThat(w.owner()).isEqualTo("StatefulSet/api");
                assertThat(w.readyReplicas()).isEqualTo(3);
                assertThat(w.affectedReady()).isEqualTo(3);
            });
            assertThat(requests).containsExactlyInAnyOrder(
                    "GET /apis/apps/v1/namespaces/shop/statefulsets/api",
                    "GET /apis/policy/v1/namespaces/shop/poddisruptionbudgets");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyDirIsSkippedUnlessExplicitlyAllowed() {
        Pod pod = new PodBuilder().withNewMetadata().addNewOwnerReference().withKind("ReplicaSet")
                .withName("app").withController(true).endOwnerReference().endMetadata()
                .withNewSpec().addNewVolume().withName("scratch").withNewEmptyDir().endEmptyDir()
                .endVolume().endSpec().build();
        assertThat(DrainImpact.skipReason(pod, EnumSet.noneOf(DrainOption.class))).contains("emptyDir");
        assertThat(DrainImpact.skipReason(pod, EnumSet.of(DrainOption.ALLOW_EMPTY_DIR))).isNull();
    }

    @Test
    void healthyPodsShareOneDisruptionAllowance() {
        PodDisruptionBudget pdb = new PodDisruptionBudgetBuilder().withNewMetadata().withName("app-budget")
                .withGeneration(1L).endMetadata().withNewSpec().withNewSelector()
                .addToMatchLabels("app", "x").endSelector().endSpec().withNewStatus()
                .withObservedGeneration(1L).withDisruptionsAllowed(1).endStatus().build();
        Pod pod = new PodBuilder().withNewMetadata().addToLabels("app","x").endMetadata()
                .withNewStatus().withPhase("Running").addNewCondition()
                .withType("Ready").withStatus("True").endCondition().endStatus().build();
        DrainImpact.Budgets budgets = new DrainImpact.Budgets(List.of(pdb));
        assertThat(budgets.evaluate(pod).action()).isEqualTo("EVICT");
        assertThat(budgets.evaluate(pod).action()).isEqualTo("PDB_BLOCK");
    }
}

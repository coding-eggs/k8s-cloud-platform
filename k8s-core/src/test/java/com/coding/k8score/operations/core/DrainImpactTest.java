package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudgetBuilder;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.List;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.CopyOnWriteArrayList;
import java.nio.charset.StandardCharsets;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import java.util.stream.IntStream;

class DrainImpactTest {
    @Test
    void missingNodeIsNotAnEmptyNodeAndCannotBeDrained() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new CopyOnWriteArrayList<String>();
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
        var config = new ConfigBuilder().withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (var client = new KubernetesClientBuilder().withConfig(config).build()) {
            var ops = new CoreV1NodeOperations(client, new CoreV1NodeConverter());
            assertThatThrownBy(() -> ops.preview("gone", false, false))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("节点不存在");
            assertThatThrownBy(() -> ops.drain("gone", true, true)).isInstanceOf(CloudPlatformException.class);
            assertThat(calls).containsExactly("GET /api/v1/nodes/gone", "GET /api/v1/nodes/gone");
            assertThat(ops.preview("empty", false, false).workloads()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void allReadyReplicasLocatedOnOneNodeAreGroupedTogether() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new CopyOnWriteArrayList<String>();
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
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        var config = new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (var client = new KubernetesClientBuilder().withConfig(config).build()) {
            var pods = IntStream.range(0,3).mapToObj(i -> new PodBuilder()
                    .withNewMetadata().withName("api-" + i).withNamespace("shop").addNewOwnerReference()
                    .withKind("StatefulSet").withName("api").withUid("set-uid").withController(true)
                    .endOwnerReference().endMetadata().withNewStatus().withPhase("Running")
                    .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build()).toList();
            var groups = new DrainImpact(client).preview(pods, false, false).workloads();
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
        var pod = new PodBuilder().withNewMetadata().addNewOwnerReference().withKind("ReplicaSet")
                .withName("app").withController(true).endOwnerReference().endMetadata()
                .withNewSpec().addNewVolume().withName("scratch").withNewEmptyDir().endEmptyDir()
                .endVolume().endSpec().build();
        assertThat(DrainImpact.skipReason(pod, false)).contains("emptyDir");
        assertThat(DrainImpact.skipReason(pod, true)).isNull();
    }

    @Test
    void healthyPodsShareOneDisruptionAllowance() {
        var pdb = new PodDisruptionBudgetBuilder().withNewMetadata().withName("app-budget")
                .withGeneration(1L).endMetadata().withNewSpec().withNewSelector()
                .addToMatchLabels("app", "x").endSelector().endSpec().withNewStatus()
                .withObservedGeneration(1L).withDisruptionsAllowed(1).endStatus().build();
        var pod = new PodBuilder().withNewMetadata().addToLabels("app","x").endMetadata()
                .withNewStatus().withPhase("Running").addNewCondition()
                .withType("Ready").withStatus("True").endCondition().endStatus().build();
        var budgets = new DrainImpact.Budgets(List.of(pdb));
        assertThat(budgets.evaluate(pod).action()).isEqualTo("EVICT");
        assertThat(budgets.evaluate(pod).action()).isEqualTo("PDB_BLOCK");
    }
}

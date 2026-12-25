package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证根据运行时版本识别 CDI 支持条件。 */
class GpuInstallationChecksTest {
    private static final String METRIC = "kubernetes_feature_enabled{name=\"DRAExtendedResource\",stage=\"\"} ";

    private static GpuOperatorPreflightDTO ready() {
        GpuOperatorPreflightDTO p = new GpuOperatorPreflightDTO();
        p.setDraAvailable(true);
        p.setPrerequisitesAccess("ALLOWED");
        p.setNamespacePolicy("UNLABELED");
        p.setOperatorOwnership("ABSENT");
        p.setReleaseOwnership("ABSENT");
        p.setPluginState("ABSENT");
        p.setNfdOwnership("ABSENT");
        p.setDiscoveredGpuNodes(0);
        p.setReportedGpuNodes(0);
        return p;
    }

    @ParameterizedTest
    @CsvSource({
            "containerd://1.6.39, UNSUPPORTED",
            "containerd://1.7.0, DEFAULT_DISABLED",
            "containerd://1.7.27-k3s1, DEFAULT_DISABLED",
            "containerd://2.0.0, DEFAULT_ENABLED",
            "containerd://2.2.1, DEFAULT_ENABLED",
            "containerd://v2.3.6, DEFAULT_ENABLED",
            "containerd://2.4.0, ALWAYS_ENABLED",
            "containerd://v2.4.3+vendor.1, ALWAYS_ENABLED",
            "containerd://2.10.0, ALWAYS_ENABLED",
            "containerd://2.4.0-rc.1, UNKNOWN",
            "containerd://2.4oops, UNKNOWN",
            "containerd://unknown, UNKNOWN",
            "cri-o://2.4.3, UNKNOWN",
            ", UNKNOWN"
    })
    void infersCdiOnlyFromRecognizedRuntimeVersions(String runtime, GpuOperatorPolicy.CdiSupport expected) {
        GpuOperatorPreflightDTO.NodeEvidence node = new GpuOperatorPreflightDTO.NodeEvidence();
        node.setRuntime(runtime);
        assertThat(node.getCdiSupport()).isEqualTo(expected);
    }

    @Test void onlyUnsupportedGpuTargetsBlockAndTheStatusSurvivesTheApiRoundTrip() {
        GpuOperatorPreflightDTO p = ready();
        GpuOperatorPreflightDTO.NodeEvidence node = new GpuOperatorPreflightDTO.NodeEvidence();
        node.setName("gpu-node1");
        node.setOs("linux");
        node.setRuntime("containerd://1.6.39");
        node.setDiscovery("ABSENT");
        p.setNodes(List.of(node));
        assertThat(GpuOperatorPolicy.helmBlock(p)).isNull();
        node.setDiscovery("DISCOVERED");
        JsonMapper json = JsonMapper.builder().build();
        String payload = json.writeValueAsString(p);
        assertThat(payload).contains("\"cdiSupport\":\"UNSUPPORTED\"");
        GpuOperatorPreflightDTO decoded =
                json.readValue(payload.replace("UNSUPPORTED", "ALWAYS_ENABLED"), GpuOperatorPreflightDTO.class);
        assertThat(GpuOperatorPolicy.helmBlock(decoded)).contains("gpu-node1", "1.6.39", "CDI");
        for (String runtime : List.of("containerd://1.7.20", "containerd://2.2.1", "containerd://2.4.3",
                "containerd://unknown", "cri-o://1.36.0")) {
            node.setRuntime(runtime);
            assertThat(GpuOperatorPolicy.helmBlock(p)).as(runtime).isNull();
        }
    }

    @Test void distinguishesMissingFromExplicitlyDisabled() {
        assertThat(GpuInstallationChecks.parseFeature(null)).isNull();
        assertThat(GpuInstallationChecks.parseFeature("# HELP " + METRIC + "0")).isNull();
        assertThat(GpuInstallationChecks.parseFeature(METRIC.replace("DRAExtendedResource", "DRAExtendedResourceOther") + "1")).isNull();
        assertThat(GpuInstallationChecks.parseFeature(METRIC + "0")).isFalse();
        assertThat(GpuInstallationChecks.parseFeature("kubernetes_feature_enabled{stage=\"Beta\",name=\"DRAExtendedResource\"} 1.0\n")).isTrue();
        GpuOperatorPreflightDTO p = ready();
        assertThat(GpuOperatorPolicy.helmBlock(p)).isNull();
        p.setApiServerDraExtendedResource(false);
        assertThat(GpuOperatorPolicy.helmBlock(p)).contains("API Server");
    }

    /** 限定探测的目标节点，并核对探测资源不会作为持久配置留下。 */
    @Test void checksOnlyGpuTargetsAndNeverPersistsTheProbe() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> requests = new CopyOnWriteArrayList<>();
        AtomicReference<String> mode = new AtomicReference<>("allow");
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            int status = 200;
            String response;
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            if (path.endsWith("/metrics")) {
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                response = METRIC + (path.contains("/nodes/") ? "0" : "1");
                if (mode.get().equals("unknown")) {
                    status = 403;
                }
            } else {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                response = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (mode.get().equals("deny")) {
                    status = 403;
                    response = "{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"code\":403,\"reason\":\"Forbidden\",\"message\":\"violates PodSecurity restricted\"}";
                }
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(bytes); }
        });
        server.start();
        try (KubernetesClient client = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()).build()) {
            GpuOperatorPreflightDTO p = ready();
            GpuOperatorPreflightDTO.NodeEvidence cpu = new GpuOperatorPreflightDTO.NodeEvidence();
            cpu.setName("cpu");
            cpu.setDiscovery("PENDING");
            GpuOperatorPreflightDTO.NodeEvidence gpu = new GpuOperatorPreflightDTO.NodeEvidence();
            gpu.setName("gpu-node1");
            gpu.setWslGpuHint(true);
            gpu.setRuntime("containerd://2.2.1");
            gpu.setOs("linux");
            p.setNodes(List.of(cpu, gpu));
            GpuInstallationChecks.inspect(client, p);
            assertThat(requests).hasSize(3).contains("GET /metrics", "GET /api/v1/nodes/gpu-node1/proxy/metrics");
            assertThat(requests).anySatisfy(request -> assertThat(request)
                    .startsWith("POST /api/v1/namespaces/gpu-operator/pods?").contains("dryRun=All"));
            assertThat(p.getPrivilegedPodCheck()).isEqualTo("PASSED");
            assertThat(p.getApiServerDraExtendedResource()).isTrue();
            assertThat(p.getKubeletDraExtendedResource()).containsOnlyKeys("gpu-node1");
            assertThat(GpuOperatorPolicy.helmBlock(p)).contains("gpu-node1");

            mode.set("deny");
            p = ready();
            GpuInstallationChecks.inspect(client, p);
            assertThat(GpuOperatorPolicy.helmBlock(p)).contains("特权 Pod");

            mode.set("unknown");
            requests.clear();
            p = ready();
            p.setNamespacePolicy("ABSENT");
            GpuInstallationChecks.inspect(client, p);
            assertThat(requests).containsExactly("GET /metrics");
            assertThat(p.getApiServerDraExtendedResource()).isNull();
            assertThat(p.getPrivilegedPodCheck()).isEqualTo("PENDING");
            assertThat(GpuOperatorPolicy.helmBlock(p)).isNull();
        } finally {
            server.stop(0);
        }
    }
}

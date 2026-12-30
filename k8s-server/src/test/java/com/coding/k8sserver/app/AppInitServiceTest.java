package com.coding.k8sserver.app;

import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppInitRequestDTO;
import com.coding.common.models.app.AppInitResultDTO;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.kube.ManifestApplier;
import com.coding.k8sserver.services.BusinessCredentials;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证初始化任务到达终态后才释放脚本的条件。 */
class AppInitServiceTest {
    private final ManifestApplier manifests = mock();
    private final KubernetesClientFactory clients = mock();
    private final AppInitService service = new AppInitService(manifests, clients,
            new TenantSchedulingGuard(mock(ResourceAccessResolver.class), clients, mock(RestrictedResourceAccess.class)),
            Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
    private final AppInitRequestDTO req = new AppInitRequestDTO();
    private final List<String> calls = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private KubernetesClient client;
    private volatile String reject = "";
    private volatile boolean alreadyRunning;
    private volatile String activation;
    private volatile String deletion;
    private volatile Job job;
    private volatile ConfigMap config;

    @BeforeEach void setup() throws IOException {
        req.setNamespace("demo"); req.setContext(new AppExecutionContext("a", "t", "c", "ns", "id", "uid"));
        req.setClusterId("test"); req.setCode("redis");
        req.setJobName("demo-init"); req.setPayload("PING");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String call = exchange.getRequestMethod() + " " + path.substring(path.indexOf("/demo/") + 6);
            calls.add(call);
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (call.equals("PATCH jobs/demo-init")) {
                activation = body;
            }
            if (call.equals("DELETE configmaps/demo-init-sql")) {
                deletion = body;
            }
            int status = call.equals(reject) ? 403 : 200;
            String json = "{\"apiVersion\":\"v1\",\"kind\":\"Status\",\"status\":\"Success\"}";
            if (status == 403) {
                json = "{\"apiVersion\":\"v1\",\"kind\":\"Status\",\"reason\":\"Forbidden\",\"code\":403}";
            } else if (call.equals("POST jobs")) {
                job = Serialization.unmarshal(body, Job.class);
                job.getMetadata().setUid("job-uid");
                job.getMetadata().setResourceVersion("11");
                json = Serialization.asJson(job);
            } else if (call.equals("POST configmaps")) {
                config = Serialization.unmarshal(body, ConfigMap.class);
                config.getMetadata().setResourceVersion("12");
                json = Serialization.asJson(config);
            } else if (call.equals("GET jobs/demo-init") || call.equals("PATCH jobs/demo-init")) {
                if (alreadyRunning) {
                    job.getSpec().setSuspend(false);
                }
                json = Serialization.asJson(job);
            }
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (exchange) { exchange.getResponseBody().write(bytes); }
        });
        server.start();
        client = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()).build();
        when(clients.getTenantClient("test", "t")).thenReturn(client);
        when(manifests.jobLogs(client, "demo-init", "demo")).thenReturn("result");
    }

    @AfterEach void close() {
        client.close();
        server.stop(0);
    }

    @ParameterizedTest @ValueSource(ints = {0, 1, -1})
    void onlyTerminalJobsReleaseTheirScriptImmediately(int exit) {
        when(manifests.waitJob(client, "demo-init", "demo", Duration.ofMinutes(10)))
                .thenReturn(new HelmResult(exit == 0, exit, "private-wait-error"));
        AppInitResultDTO result = service.run(req);
        assertThat(result.isOk()).isEqualTo(exit == 0);
        assertThat(result.getMessage()).doesNotContain("private-");
        assertThat(result.getLogTail()).isEqualTo("result");
        assertThat(calls).startsWith("POST jobs", "POST configmaps", "PATCH jobs/demo-init");
        assertThat(job.getSpec().getSuspend()).isTrue();
        assertThat(job.getSpec().getTemplate().getSpec().getAffinity()).isNull();
        assertThat(activation).contains("/metadata/uid", "job-uid", "/spec/suspend", "false");
        assertThat(config.getMetadata().getOwnerReferences()).singleElement().satisfies(owner -> {
            assertThat(owner.getUid()).isEqualTo("job-uid");
            assertThat(owner.getName()).isEqualTo("demo-init");
        });
        assertThat(config.getData().get("payload")).startsWith("PING");
        assertThat(calls.contains("DELETE configmaps/demo-init-sql")).isEqualTo(exit != -1);
        if (exit != -1) {
            assertThat(deletion).contains("preconditions", "resourceVersion", "12");
        }
    }

    @Test void rejectedJobNeverWritesPayload() {
        reject = "POST jobs";
        assertThat(service.run(req).isOk()).isFalse();
        assertThat(calls).containsExactly("POST jobs");
    }

    @Test void existingConfigIsNeverOverwrittenOrDeleted() {
        reject = "POST configmaps";
        assertThat(service.run(req).isOk()).isFalse();
        assertThat(calls).contains("DELETE jobs/demo-init").doesNotContain("DELETE configmaps/demo-init-sql");
    }

    @Test void failedActivationCleansUpSuspendedJobAndScript() {
        reject = "PATCH jobs/demo-init";
        assertThat(service.run(req).isOk()).isFalse();
        assertThat(calls).contains("DELETE jobs/demo-init", "DELETE configmaps/demo-init-sql");
    }

    @Test void uncertainActivationNeverDeletesARunningJobOrScript() {
        reject = "PATCH jobs/demo-init";
        alreadyRunning = true;
        assertThat(service.run(req).isOk()).isFalse();
        assertThat(calls).contains("GET jobs/demo-init").doesNotContain("DELETE jobs/demo-init", "DELETE configmaps/demo-init-sql");
    }

    @Test void cleanupFailureDoesNotReplaceTheScriptResult() {
        reject = "DELETE configmaps/demo-init-sql";
        when(manifests.waitJob(client, "demo-init", "demo", Duration.ofMinutes(10)))
                .thenReturn(new HelmResult(true, 0, "ok"));
        AppInitResultDTO result = service.run(req);
        assertThat(result.isOk()).isTrue();
        assertThat(result.getLogTail()).isEqualTo("result");
        assertThat(calls).contains("DELETE configmaps/demo-init-sql");
    }
}

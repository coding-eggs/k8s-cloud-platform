package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import io.fabric8.kubernetes.client.RequestConfig;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.dsl.NamespaceableResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfigurationBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.function.Consumer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GpuQuotaWebhookRegistrationTest {
    private final GpuQuotaWebhookProperties settings = new GpuQuotaWebhookProperties();

    @Test void checksAllFinalPodWritesAndBindingPathsInOnlyTheIntendedNamespace() {
        settings.setBaseUrl("https://admission.example.org");
        settings.setCaBundle("Y2E=");
        var manifest = new GpuQuotaWebhookRegistration(null, settings, null).desired("cluster-1", "training", "uid-1");
        var recreated = new GpuQuotaWebhookRegistration(null, settings, null).desired("cluster-1", "training", "uid-2");
        assertThat(manifest.getMetadata().getOwnerReferences().getFirst().getUid()).isEqualTo("uid-1");
        assertThat(manifest.getMetadata().getName()).isNotEqualTo(recreated.getMetadata().getName());
        assertThat(GpuQuotaWebhookRegistration.matches(manifest, recreated)).isFalse();
        var hook = manifest.getWebhooks().getFirst();
        assertThat(hook.getNamespaceSelector().getMatchLabels())
                .containsExactlyEntriesOf(Map.of("kubernetes.io/metadata.name", "training"));
        assertThat(hook.getFailurePolicy()).isEqualTo("Fail");
        assertThat(hook.getSideEffects()).isEqualTo("NoneOnDryRun");
        assertThat(hook.getRules().getFirst().getResources())
                .contains("pods", "pods/resize", "pods/ephemeralcontainers", "pods/binding", "bindings");
        assertThat(hook.getRules().getFirst().getOperations()).containsExactly("CREATE", "UPDATE");
        assertThat(hook.getMatchConditions().getFirst().getExpression())
                .contains("oldObject", "initContainers", "ephemeralContainers", "resourceClaims", "limits", "requests");
        assertThat(hook.getClientConfig().getUrl()).isEqualTo("https://admission.example.org/admission/gpu/cluster-1");

        assertThat(hook.getClientConfig().getService()).isNull();
        assertThat(hook.getClientConfig().getCaBundle()).isEqualTo("Y2E=");
        var drifted = new ValidatingWebhookConfigurationBuilder(manifest)
                .editFirstWebhook().withFailurePolicy("Ignore").endWebhook().build();
        assertThat(GpuQuotaWebhookRegistration.matches(manifest, drifted)).isFalse();
        assertThat(GpuQuotaWebhookRegistration.matches(manifest, manifest)).isTrue();
    }

    @Test void dryRunCanOutlastTheSharedClientTimeoutWithoutMutatingIt() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/namespaces/training/pods", exchange -> {
            try (exchange) {
                if (!"dryRun=All".equals(exchange.getRequestURI().getQuery())) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                exchange.getRequestBody().readAllBytes();
                java.util.concurrent.locks.LockSupport.parkNanos(300_000_000L);
                var reply = "{\"kind\":\"Status\",\"code\":403,\"message\":\"probe\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(403, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        server.start();
        var config = new ConfigBuilder().withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort())
                .withRequestTimeout(100).build();
        try (var client = new KubernetesClientBuilder().withConfig(config).build()) {
            var scoped = GpuQuotaWebhookRegistration.probeClient(client);
            var pod = new io.fabric8.kubernetes.api.model.PodBuilder().withNewMetadata()
                    .withName("probe").withNamespace("training").endMetadata().build();
            assertThatThrownBy(() -> scoped.resource(pod).dryRun().create())
                    .isInstanceOfSatisfying(KubernetesClientException.class, e -> assertThat(e.getCode()).isEqualTo(403));
            assertThat(client.getConfiguration().getRequestTimeout()).isEqualTo(100);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void firstEnableChecksTlsBeforeMatchingAnyLivePodAndCanResume(boolean managed) {
        if (!managed) {
            settings.setBaseUrl("https://gpu.example.org");
            settings.setSourceIps(Map.of("west", "192.0.2.1"));
        }
        KubernetesClientFactory clients = mock();
        var client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("west")).thenReturn(client);
        var service = new GpuQuotaWebhookRegistration(clients, settings, new GpuQuotaWebhookSources(settings, clients));
        if (managed) {
            var gateway = mock(GpuAdmissionGateway.class);
            var endpoint = settings.gatewayConfig("ackcp.cloud", 20453, GpuAdmissionRoute.newBinding());
            when(gateway.current("west")).thenReturn(endpoint);
            doAnswer(call -> {
                call.<Consumer<WebhookClientConfig>>getArgument(1).accept(endpoint);
                return null;
            }).when(gateway).install(eq("west"), any());
            ReflectionTestUtils.setField(service, "gateway", gateway);
        }
        Resource<Namespace> ns = mock();
        when(client.namespaces().withName("training")).thenReturn(ns);
        when(ns.get()).thenReturn(new NamespaceBuilder().withNewMetadata().withName("training")
                .withUid("uid-1").endMetadata().build());
        var stored = new AtomicReference<ValidatingWebhookConfiguration>();
        when(client.resource(any(ValidatingWebhookConfiguration.class))).thenAnswer(i -> {
            ValidatingWebhookConfiguration manifest = i.getArgument(0);
            NamespaceableResource<ValidatingWebhookConfiguration> resource = mock();
            when(resource.get()).thenAnswer(call -> stored.get());
            when(resource.create()).thenAnswer(call -> {
                stored.set(manifest);
                return manifest;
            });
            when(resource.lockResourceVersion()).thenReturn(resource);
            when(resource.update()).thenAnswer(call -> {
                stored.set(manifest);
                return manifest;
            });
            return resource;
        });
        when(client.newClient(any(RequestConfig.class))).thenReturn(client);
        doReturn(client).when(client).adapt(KubernetesClient.class);
        var ready = new AtomicBoolean();
        var timeouts = new AtomicInteger();
        when(client.resource(any(Pod.class))).thenAnswer(i -> {
            Pod pod = i.getArgument(0);
            NamespaceableResource<Pod> resource = mock();
            when(resource.dryRun()).thenReturn(resource);
            when(resource.create()).thenAnswer(call -> {
                if (!ready.get()) throw refused(500, managed
                        ? "TLS error at " + stored.get().getWebhooks().getFirst().getClientConfig().getUrl() : "TLS error");
                if (timeouts.getAndUpdate(count -> Math.max(0, count - 1)) > 0) {
                    assertThat(stored.get().getWebhooks().getFirst().getName()).startsWith("probe.");
                    throw new KubernetesClientException("The timeout period of 10000ms has been exceeded while executing POST");
                }
                var hook = stored.get().getWebhooks().getFirst();
                throw refused(403, "admission webhook \"" + hook.getName()
                        + "\" denied the request: gpu quota admission probe " + pod.getMetadata().getName());
            });
            return resource;
        });

        assertThatThrownBy(() -> service.install("west", "training", "uid-1"))
                .hasMessageContaining(managed ? "请检查入口 DNS" : "TLS error")
                .hasMessageNotContaining("/admission/gpu/gw-");
        var staged = stored.get().getWebhooks().getFirst();
        assertThat(staged.getName()).startsWith("probe.");
        if (managed) assertThat(staged.getClientConfig().getUrl()).startsWith("https://ackcp.cloud:20453/admission/gpu/gw-");
        assertThat(staged.getMatchConditions()).anySatisfy(c ->
                assertThat(c.getExpression()).contains("request.dryRun", "gpu-quota-probe-"));
        assertThat(service.verified("west", "training", "uid-1")).isFalse();

        ready.set(true);
        if (managed) {
            timeouts.set(3);
            assertThatThrownBy(() -> service.install("west", "training", "uid-1"))
                    .hasMessageContaining("回调超时").hasMessageNotContaining("/admission/gpu/gw-");
            assertThat(timeouts.get()).isOne();
            assertThat(stored.get().getWebhooks().getFirst().getName()).startsWith("probe.");
            // 剩余一次超时，随后必须收到匹配的挑战应答才能转为正式规则。
        }
        service.install("west", "training", "uid-1");
        assertThat(service.verified("west", "training", "uid-1")).isTrue();
        assertThat(stored.get().getWebhooks().getFirst().getMatchConditions()).hasSize(1);
        if (managed) {
            var original = stored.get();
            original.getMetadata().setResourceVersion("9");
            var url = original.getWebhooks().getFirst().getClientConfig().getUrl();
            var moved = new WebhookClientConfig();
            moved.setUrl(url.replace(":20453/", ":20481/"));
            GpuQuotaWebhookRegistration.moveEndpoint(client, original, moved);
            var newHook = stored.get().getWebhooks().getFirst();
            assertThat(newHook.getClientConfig().getUrl()).isEqualTo(moved.getUrl());
            assertThat(newHook.getFailurePolicy()).isEqualTo("Fail");
            assertThat(newHook.getRules()).isEqualTo(original.getWebhooks().getFirst().getRules());
            assertThat(stored.get().getMetadata().getResourceVersion()).isEqualTo("9");
            GpuQuotaWebhookRegistration.moveEndpoint(client, stored.get(), moved);
            var foreign = new ValidatingWebhookConfigurationBuilder(stored.get())
                    .editMetadata().withName("another-webhook").endMetadata().build();
            assertThatThrownBy(() -> GpuQuotaWebhookRegistration.moveEndpoint(client, foreign, moved))
                    .hasMessageContaining("归属");
            when(ns.get()).thenReturn(new NamespaceBuilder().withNewMetadata().withName("training")
                    .withUid("uid-recreated").endMetadata().build());
            assertThatThrownBy(() -> GpuQuotaWebhookRegistration.moveEndpoint(client, stored.get(), moved))
                    .hasMessageContaining("UID");
        }
    }

    @Test void staleNamespaceUidCannotRegisterOrVerifyTheNewNamespace() {
        var clients = mock(KubernetesClientFactory.class);
        var client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("west")).thenReturn(client);
        var recreated = new NamespaceBuilder().withNewMetadata()
                .withName("training").withUid("uid-2").endMetadata().build();
        Resource<Namespace> resource = mock();
        when(client.namespaces().withName("training")).thenReturn(resource);
        when(resource.get()).thenReturn(recreated);
        var service = new GpuQuotaWebhookRegistration(clients, settings, null);
        assertThatThrownBy(() -> service.install("west", "training", "uid-1"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("UID");
        assertThat(service.verified("west", "training", "uid-1")).isFalse();
    }

    @Test void aTimeoutRbacFailureAndAnotherHookDoNotProveEnforcement() {
        String name = "gpu-quota-probe-test";
        String hook = "uid-1.gpu-quota.platform.coding.com";
        String proof = "admission webhook \"" + hook + "\" denied the request: gpu quota admission probe " + name;
        assertThat(GpuQuotaWebhookRegistration.confirmsProbe(refused(403, proof), hook, name)).isTrue();
        assertThat(GpuQuotaWebhookRegistration.confirmsProbe(refused(504, proof), hook, name)).isFalse();
        assertThat(GpuQuotaWebhookRegistration.confirmsProbe(refused(403, "forbidden"), hook, name)).isFalse();
        assertThat(GpuQuotaWebhookRegistration.confirmsProbe(refused(403, proof), "uid-2.example.org", name)).isFalse();
        assertThat(GpuQuotaWebhookRegistration.confirmsProbe(refused(403, proof), hook, "new-nonce")).isFalse();
    }

    private static KubernetesClientException refused(int code, String reason) {
        var status = new StatusBuilder().withCode(code).withMessage(reason).build();
        return new KubernetesClientException(status);
    }

    @Test void registrationUsesTheTlsEntrypointServiceAndPublicCa(@TempDir Path dir) throws Exception {
        var ca = Files.writeString(dir.resolve("ca.crt"), "test-ca");
        settings.setCaFile(ca.toString());
        settings.setServiceClusterId("east");
        settings.setServiceNamespace("ingress");
        settings.setServiceName("gpu-entry");
        settings.setBaseUrl("https://admission.example.org:9443/");
        var local = settings.clientConfig("east");
        assertThat(local.getUrl()).isNull();
        assertThat(local.getService().getName()).isEqualTo("gpu-entry");
        assertThat(local.getService().getNamespace()).isEqualTo("ingress");
        assertThat(local.getService().getPort()).isEqualTo(443);
        assertThat(local.getService().getPath()).isEqualTo("/admission/gpu/east");
        assertThat(Base64.getDecoder().decode(local.getCaBundle())).isEqualTo(Files.readAllBytes(ca));
        assertThat(settings.clientConfig("west").getUrl()).isEqualTo("https://admission.example.org:9443/admission/gpu/west");
    }

    @Test void registrationNeedsAnHttpsEndpointButNoServerKeyPair() {
        assertThatThrownBy(() -> settings.clientConfig("east")).hasMessageContaining("HTTPS");
        settings.setBaseUrl("https://admission.example.org");
        var config = settings.clientConfig("east");
        assertThat(config.getCaBundle()).isNull();
        assertThat(config.getUrl()).isEqualTo("https://admission.example.org/admission/gpu/east");
        assertThatThrownBy(() -> settings.clientConfig("../east")).isInstanceOf(IllegalStateException.class);
        for (String bad : new String[]{"https://", "http://admission.example.org", "https://user@example.org",
                "https://example.org/?id=a", "https://example.org/#x", "https://example.org/path"}) {
            settings.setBaseUrl(bad);
            assertThatThrownBy(() -> settings.clientConfig("east")).isInstanceOf(IllegalStateException.class);
        }
    }
}

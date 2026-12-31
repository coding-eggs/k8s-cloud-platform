package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserPasswordRequestDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.helm.HelmValuesFile;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 密码、命令及上游响应不能通过异常消息、日志或二次包装进入用户可读渠道。 */
@ExtendWith(OutputCaptureExtension.class)
class MiddlewareFailureTest {
    private final KubernetesClient client = mock(KubernetesClient.class);
    private final MiddlewareUserRef ref = new MiddlewareUserRef("orders", "demo", "id");

    @Test
    void podExecTransportErrorIsNotReturned(CapturedOutput output) {
        when(client.pods()).thenThrow(new IllegalStateException("private-transport"));
        assertThatThrownBy(() -> PodExec.run(client, "demo", "pod", "mysql", "private-stdin", "command"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("命令").hasMessageNotContaining("private-");
        assertThat(output.getAll()).doesNotContain("private-");
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "read", "write"})
    void failureAfterAccountChangeKeepsTheCompletedStep(String phase, CapturedOutput output) {
        MiddlewareUserAdapter adapter = mock(MiddlewareUserAdapter.class);
        when(adapter.code()).thenReturn("mysql");
        MiddlewareClients clients = mock(MiddlewareClients.class);
        when(clients.namespaced("t", "c", "demo")).thenReturn(client);
        MiddlewareUserService service = new MiddlewareUserService(List.of(adapter), clients);
        IllegalStateException failure = new IllegalStateException("private-secret");
        try (MockedStatic<UsersSecret> secrets = mockStatic(UsersSecret.class)) {
            if ("create".equals(phase)) {
                secrets.when(() -> UsersSecret.put(eq(client), eq("demo"), eq("orders"), eq("alice"),
                        anyString(), eq("只读"))).thenThrow(failure);
                assertThatThrownBy(() -> service.create("mysql", createRequest()))
                        .isInstanceOf(CloudPlatformException.class).hasMessageContaining("账号已创建")
                        .hasMessageContaining("Secret").hasMessageNotContaining("private-");
                verify(adapter).create(client, ref, "alice", "private-fixture", "只读");
            } else {
                failPasswordSync(secrets, phase, failure);
                assertThatThrownBy(() -> service.changePassword("mysql", passwordRequest()))
                        .isInstanceOf(CloudPlatformException.class).hasMessageContaining("口令已生效")
                        .hasMessageContaining("Secret").hasMessageNotContaining("private-");
                verify(adapter).changePassword(client, ref, "alice", "private-fixture");
            }
        }
        assertThat(output.getAll()).doesNotContain("private-secret", "private-fixture");
    }

    private void failPasswordSync(MockedStatic<UsersSecret> secrets, String phase, RuntimeException failure) {
        if ("read".equals(phase)) {
            secrets.when(() -> UsersSecret.read(client, "demo", "orders")).thenThrow(failure);
            return;
        }
        Secret current = new SecretBuilder().build();
        secrets.when(() -> UsersSecret.read(client, "demo", "orders")).thenReturn(current);
        secrets.when(() -> UsersSecret.passwords(current)).thenReturn(Map.of("alice", "old"));
        secrets.when(() -> UsersSecret.putPassword(client, "demo", "orders", current, "alice", "private-fixture"))
                .thenThrow(failure);
    }

    private MiddlewareUserCreateRequestDTO createRequest() {
        MiddlewareUserCreateRequestDTO request = new MiddlewareUserCreateRequestDTO();
        request.setName("orders");
        request.setInstanceId("id");
        request.setTenantId("t");
        request.setClusterId("c");
        request.setNamespace("demo");
        request.setUsername("alice");
        request.setRole("只读");
        request.setPassword("private-fixture");
        return request;
    }

    private MiddlewareUserPasswordRequestDTO passwordRequest() {
        MiddlewareUserPasswordRequestDTO request = new MiddlewareUserPasswordRequestDTO();
        request.setName("orders");
        request.setInstanceId("id");
        request.setTenantId("t");
        request.setClusterId("c");
        request.setNamespace("demo");
        request.setUsername("alice");
        request.setNewPassword("private-fixture");
        return request;
    }

    @Test
    void invalidAccountsDoNotLeakJsonFragments(CapturedOutput output) {
        assertThatThrownBy(() -> RabbitmqUserAdapter.parseUsers("privateRabbit"))
                .hasMessageContaining("RabbitMQ").hasMessageNotContaining("privateRabbit");
        assertThatThrownBy(() -> MilvusUserAdapter.parseNames("privateMilvus"))
                .hasMessageContaining("Milvus").hasMessageNotContaining("privateMilvus");
        assertThat(output.getAll()).doesNotContain("privateRabbit", "privateMilvus");
    }

    /** 在实际选择凭据后模拟 HTTP 请求构建失败，不向集群域名发送请求。 */
    @Test
    void middlewareTransportDoesNotExposeServiceAddress(CapturedOutput output) throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture();
             MockedStatic<HttpRequest> http = mockStatic(HttpRequest.class)) {
            String prefix = "/api/v1/namespaces/demo/secrets/orders-";
            api.get(prefix + "default-user", new SecretBuilder().addToData("username", "dQ==")
                    .addToData("password", "cA==").build());
            api.get(prefix + "es-elastic-user", new SecretBuilder().addToData("elastic", "cA==").build());
            HttpRequest.Builder builder = mock(HttpRequest.Builder.class, RETURNS_SELF);
            http.when(() -> HttpRequest.newBuilder(any(URI.class))).thenReturn(builder);
            when(builder.GET()).thenThrow(new IllegalStateException("private-network"));
            assertThatThrownBy(() -> new RabbitmqUserAdapter().list(api.client, ref))
                    .hasMessageContaining("RabbitMQ").hasMessageNotContaining("private-network")
                    .hasMessageNotContaining(".svc");
            GenericKubernetesResource cr = new GenericKubernetesResource();
            cr.setAdditionalProperty("spec", Map.of("http", Map.of("tls",
                    Map.of("selfSignedCertificate", Map.of("disabled", true)))));
            assertThatThrownBy(() -> ElasticsearchRest.call(api.client, "demo", "orders", cr, "GET", "/users",
                    null, Duration.ofSeconds(1))).hasMessageContaining("Elasticsearch")
                    .hasMessageNotContaining("private-network").hasMessageNotContaining(".svc");
        }
        assertThat(output.getAll()).doesNotContain("private-network");
    }

    @Test
    void nacosTemporaryFileFailureHidesThePath() {
        NacosChartInstaller installer = new NacosChartInstaller(null, null, null);
        try (MockedStatic<HelmValuesFile> files = mockStatic(HelmValuesFile.class)) {
            files.when(() -> HelmValuesFile.write(eq("nacos-values-"), anyString()))
                    .thenThrow(new IOException("private-path"));
            assertThatThrownBy(() -> installer.create(new MiddlewareCreateRequestDTO()))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("values")
                    .hasMessageNotContaining("private-path");
        }
    }

    /** 密码和 SQL 也可能出现在 stderr，非零退出只保留退出码。 */
    @Test
    void commandFailureReportsOnlyExitCode(CapturedOutput output) throws IOException {
        MixedOperation<Pod, PodList, PodResource> pods = mock();
        NonNamespaceOperation<Pod, PodList, PodResource> scoped = mock();
        PodResource pod = mock();
        ContainerResource container = mock(ContainerResource.class, RETURNS_SELF);
        when(client.pods()).thenReturn(pods);
        when(pods.inNamespace("demo")).thenReturn(scoped);
        when(scoped.withName("pod")).thenReturn(pod);
        when(pod.inContainer("mysql")).thenReturn(container);
        ExecWatch watch = mock(ExecWatch.class);
        when(watch.getInput()).thenReturn(OutputStream.nullOutputStream());
        when(watch.exitCode()).thenReturn(CompletableFuture.completedFuture(17));
        // 模拟进程在失败时把敏感内容写到调用方提供的错误流。
        doAnswer(call -> {
            OutputStream stderr = call.getArgument(0);
            stderr.write("private-stderr".getBytes(StandardCharsets.UTF_8));
            return container;
        }).when(container).writingError(any(OutputStream.class));
        when(container.exec("command")).thenReturn(watch);
        assertThatThrownBy(() -> PodExec.run(client, "demo", "pod", "mysql", "private-stdin", "command"))
                .hasMessageContaining("exit 17").hasMessageNotContaining("private-");
        verify(watch).close();
        assertThat(output.getAll()).doesNotContain("private-");
    }
}

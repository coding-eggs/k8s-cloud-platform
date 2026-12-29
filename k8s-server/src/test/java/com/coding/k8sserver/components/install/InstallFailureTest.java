package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.OtelEsSecretRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.SecretConsumers;
import com.coding.k8sserver.services.K8sProvisioningService;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** 验证凭据同步的写入进度，以及配置和集群错误的可见范围。 */
@ExtendWith(OutputCaptureExtension.class)
class InstallFailureTest {

    @Test
    void workloadRollFailureReportsWrittenSecret(CapturedOutput output) {
        KubernetesClient client = mock(KubernetesClient.class);
        try (MockedStatic<SecretConsumers> consumers = mockStatic(SecretConsumers.class)) {
            consumers.when(() -> SecretConsumers.alignConsumers(client, "demo", "target", "hash"))
                    .thenThrow(new IllegalStateException("private-roll"));
            CloudPlatformException failure = catchThrowableOfType(CloudPlatformException.class,
                    () -> InstallSecrets.rollSecretConsumers(client, "demo", "target", "hash"));
            assertThat(failure.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
            assertThat(failure.getMsg()).contains("Secret 已更新", "滚动").doesNotContain("private-");
            assertThat(output.getAll()).doesNotContain("private-");
        }
    }

    @Test
    void collectorRollFailureReportsWrittenCredential(CapturedOutput output) throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture();
             MockedStatic<SecretConsumers> consumers = mockStatic(SecretConsumers.class)) {
            KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
            when(factory.getAdminClient("demo")).thenReturn(api.client);
            Secret secret = new SecretBuilder().withNewMetadata().withName("source").endMetadata()
                    .addToData("username", "dXNlcg==").addToData("password", "cGFzcw==").build();
            api.get("/api/v1/namespaces/demo/secrets/source", secret);
            String target = "/api/v1/namespaces/demo/secrets/target";
            api.write("PATCH", target, 200, secret);
            consumers.when(() -> SecretConsumers.alignCollector(api.client, "demo", "collector", "target", null))
                    .thenThrow(new IllegalStateException("private-collector"));
            OtelEsSecretRequestDTO request = new OtelEsSecretRequestDTO();
            request.setClusterId("demo");
            request.setNamespace("demo");
            request.setSecretName("source");
            request.setTargetNamespace("demo");
            request.setTargetSecretName("target");
            request.setCollectorName("collector");

            CloudPlatformException failure = catchThrowableOfType(CloudPlatformException.class,
                    () -> new OtelLifecycle(factory).otelEsSecret(request));
            assertThat(api.written("PATCH", target)).isNotNull();
            assertThat(failure.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
            assertThat(failure.getMsg()).contains("Secret 已更新", "collector").doesNotContain("private-");
            assertThat(output.getAll()).doesNotContain("private-");
        }
    }

    @Test
    void probeNeverEchoesKubeconfig(CapturedOutput output) {
        K8sProvisioningService service = new K8sProvisioningService(null, null, null, null, null);
        try (MockedStatic<Config> config = mockStatic(Config.class)) {
            config.when(() -> Config.fromKubeconfig("fixture"))
                    .thenThrow(new IllegalArgumentException("private-kube"));
            CloudPlatformException failure = catchThrowableOfType(CloudPlatformException.class,
                    () -> service.probeKubeconfig("fixture"));
            assertThat(failure.getCode()).isEqualTo(10017);
            assertThat(failure.getMsg()).isNotBlank().doesNotContain("private-");
            assertThat(output.getAll()).doesNotContain("private-");
        }
    }
}

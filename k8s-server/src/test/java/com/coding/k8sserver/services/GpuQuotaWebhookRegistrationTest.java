package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfigurationBuilder;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GpuQuotaWebhookRegistrationTest {
    private final GpuQuotaWebhookProperties settings = new GpuQuotaWebhookProperties();

    @Test void checksAllFinalPodWritesAndBindingPathsInOnlyTheIntendedNamespace() {
        settings.setBaseUrl("https://admission.example.org");
        settings.setClientSha256(Map.of("cluster-1", "a".repeat(64)));
        var manifest = new GpuQuotaWebhookRegistration(null, settings).desired("cluster-1", "training", "uid-1");
        var recreated = new GpuQuotaWebhookRegistration(null, settings).desired("cluster-1", "training", "uid-2");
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

        var drifted = new ValidatingWebhookConfigurationBuilder(manifest)
                .editFirstWebhook().withFailurePolicy("Ignore").endWebhook().build();
        assertThat(GpuQuotaWebhookRegistration.matches(manifest, drifted)).isFalse();
        assertThat(GpuQuotaWebhookRegistration.matches(manifest, manifest)).isTrue();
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
        var service = new GpuQuotaWebhookRegistration(clients, settings);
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

    @Test void rejectsMissingIdentityDuplicateIdentityAndInsecureAddress() {
        settings.setBaseUrl("https://admission.example.org");
        assertThatThrownBy(() -> settings.url("east")).isInstanceOf(IllegalStateException.class);
        settings.setClientSha256(Map.of("east", "b".repeat(64), "west", "B".repeat(64)));
        assertThatThrownBy(() -> settings.url("east")).isInstanceOf(IllegalStateException.class);
        settings.setClientSha256(Map.of("east", "b".repeat(64)));
        settings.setBaseUrl("http://admission.example.org");
        assertThatThrownBy(() -> settings.url("east")).isInstanceOf(IllegalStateException.class);
    }
}

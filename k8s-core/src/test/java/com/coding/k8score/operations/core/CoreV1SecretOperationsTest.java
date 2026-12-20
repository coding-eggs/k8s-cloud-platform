package com.coding.k8score.operations.core;

import com.coding.k8score.converter.impl.core.CoreV1SecretConverter;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ManagedFieldsEntry;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.SecretList;
import io.fabric8.kubernetes.api.model.SecretListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CoreV1SecretOperationsTest {
    private static final String OWNER = "platform.coding/managed-by";
    private static final String CERT = "cert-manager.io/certificate-name";
    private static final String APPLIED = "kubectl.kubernetes.io/last-applied-configuration";
    private static final String PRIVATE = Base64.getEncoder().encodeToString("private-key".getBytes(StandardCharsets.UTF_8));

    private Secret secret(String owner) {
        var source = new SecretBuilder().withNewMetadata().withName("web-tls").withNamespace("demo")
                .addToLabels(OWNER, owner)
                .addToAnnotations(CERT, "web-certificate")
                .addToAnnotations(APPLIED, "original-manifest-" + PRIVATE)
                .addToAnnotations("custom", "sensitive-note").endMetadata()
                .withType("kubernetes.io/tls")
                .withData(Map.of("tls.key", PRIVATE, "tls.crt", "Y2VydA=="))
                .withStringData(Map.of("extra", "plaintext-value")).build();
        source.getMetadata().setManagedFields(List.of(new ManagedFieldsEntry()));
        return source;
    }

    private CoreV1SecretOperations operations(Secret source) {
        KubernetesClient client = mock();
        MixedOperation<Secret, SecretList, Resource<Secret>> secrets = mock();
        NonNamespaceOperation<Secret, SecretList, Resource<Secret>> ns = mock();
        Resource<Secret> resource = mock();
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("demo")).thenReturn(ns);
        when(ns.withName("web-tls")).thenReturn(resource);
        when(resource.get()).thenReturn(source);
        when(ns.list(any(ListOptions.class))).thenReturn(new SecretListBuilder().withItems(source).build());
        return new CoreV1SecretOperations(client, new CoreV1SecretConverter());
    }

    @Test void listDetailAndYamlHideAllCertificateDataAndUntrustedAnnotations() {
        var source = secret("cert-manager");
        var ops = operations(source);
        for (var dto : List.of(ops.get("demo", "web-tls"), ops.list("demo", null, null).getFirst())) {
            assertThat(dto.getData()).containsOnlyKeys("tls.key", "tls.crt", "extra");
            assertThat(dto.getData().values()).containsOnly("******");
            assertThat(dto.getAnnotations()).containsOnlyKeys(CERT).containsEntry(CERT, "web-certificate");
            assertThat(dto.getLabels()).containsEntry(OWNER, "cert-manager");
        }
        assertThat(ops.yaml("demo", "web-tls"))
                .contains("tls.key", "tls.crt", "extra", "******", CERT, "web-certificate")
                .doesNotContain(PRIVATE, "private-key", "Y2VydA==", "plaintext-value", APPLIED,
                        "original-manifest", "sensitive-note", "managedFields");
        assertThat(source.getData()).containsEntry("tls.key", PRIVATE);
        assertThat(source.getStringData()).containsEntry("extra", "plaintext-value");
        assertThat(source.getMetadata().getAnnotations()).containsKey(APPLIED);
        assertThat(source.getMetadata().getManagedFields()).hasSize(1);
    }

    @Test void aManagedSecretWithoutAnnotationsStillHidesMalformedBase64() {
        var source = secret("cert-manager");
        source.getMetadata().setAnnotations(null);
        source.setData(Map.of("unexpected", "not valid base64"));
        var dto = new CoreV1SecretConverter().revert(source);
        assertThat(dto.getData()).containsEntry("unexpected", "******");
        assertThat(dto.getAnnotations()).isNullOrEmpty();
    }

    @Test void unrelatedSecretsRetainDecodedDataAndYamlWithoutMutatingTheClientObject() {
        var source = secret("other");
        var ops = operations(source);
        var dto = ops.get("demo", "web-tls");
        assertThat(dto.getData()).containsEntry("tls.key", "private-key").containsEntry("tls.crt", "cert");
        assertThat(dto.getAnnotations()).containsEntry("custom", "sensitive-note");
        assertThat(ops.yaml("demo", "web-tls")).contains(PRIVATE, "plaintext-value", APPLIED)
                .doesNotContain("managedFields");
        assertThat(source.getMetadata().getManagedFields()).hasSize(1);
    }
}

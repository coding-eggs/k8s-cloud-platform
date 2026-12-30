package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.SecretDTO;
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
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证列表、详情及 YAML 中证书内容的隐藏。 */
class CoreV1SecretOperationsTest {
    private static final String OWNER = "platform.coding/managed-by";
    private static final String CERT = "cert-manager.io/certificate-name";
    private static final String APPLIED = "kubectl.kubernetes.io/last-applied-configuration";
    private static final String PRIVATE = Base64.getEncoder().encodeToString("private-key".getBytes(StandardCharsets.UTF_8));

    private Secret secret(String owner) {
        Secret source = new SecretBuilder().withNewMetadata().withName("web-tls").withNamespace("demo")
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
        when(ns.withName(source.getMetadata().getName())).thenReturn(resource);
        when(resource.get()).thenReturn(source);
        when(ns.list(any(ListOptions.class))).thenReturn(new SecretListBuilder().withItems(source).build());
        return new CoreV1SecretOperations(client, new CoreV1SecretConverter());
    }

    @Test void listDetailAndYamlHideAllCertificateDataAndUntrustedAnnotations() {
        Secret source = secret("cert-manager");
        CoreV1SecretOperations ops = operations(source);
        for (SecretDTO dto : List.of(ops.get("demo", "web-tls"), ops.list("demo", null, null).getFirst())) {
            assertThat(dto.getKeyCount()).isEqualTo(3);
            assertThat(dto.getData()).isEmpty();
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
        Secret source = secret("cert-manager");
        source.getMetadata().setAnnotations(null);
        source.setData(Map.of("unexpected", "not valid base64"));
        SecretDTO dto = new CoreV1SecretConverter().revert(source);
        assertThat(dto.getKeys()).containsExactly("extra", "unexpected");
        assertThat(dto.getAnnotations()).isNullOrEmpty();
    }

    @Test void ordinarySecretRequiresExplicitReveal() {
        Secret source = secret("other");
        source.setType("Opaque");
        CoreV1SecretOperations ops = operations(source).withPolicy(s -> "GENERAL");
        assertThat(ops.list("demo", null, null).getFirst().getKeys()).isNull();
        SecretDTO dto = ops.get("demo", "web-tls");
        assertThat(dto.getKeys()).containsExactly("extra", "tls.crt", "tls.key");
        assertThat(dto.getData()).isEmpty();
        assertThat(dto.getAnnotations()).doesNotContainKeys("custom", APPLIED);
        assertThat(ops.yaml("demo", "web-tls")).doesNotContain(PRIVATE, "plaintext-value", APPLIED, "managedFields");
        assertThat(ops.reveal("demo", "web-tls").getData()).containsEntry("tls.key", "private-key");
        Assertions.assertThatThrownBy(() -> operations(source).reveal("demo", "web-tls"))
                .hasMessageContaining("不允许");
    }

    @Test
    void referencingBusinessSecretsDoesNotGrantManagementOrReveal() {
        Secret source = new SecretBuilder().withNewMetadata().withNamespace("demo").withName("api-key").endMetadata()
                .withType("bootstrap.kubernetes.io/token").withData(Map.of("key", PRIVATE)).build();
        CoreV1SecretOperations ops = operations(source).withPolicy(s -> "REFERENCE");
        SecretDTO summary = ops.list("demo", null, null).getFirst();
        assertThat(summary.getPurpose()).isEqualTo("REFERENCE");
        assertThat(summary.getKeys()).isNull();
        SecretDTO detail = ops.get("demo", "api-key");
        assertThat(detail.getKeys()).containsExactly("key");
        assertThat(detail.getData()).isEmpty();
        // 可在 Pod 中引用不等于可在 Secret 页面查看原值或修改受管对象。
        for (String purpose : List.of("REFERENCE", "TLS", "PULL", "DEPENDENCY", "BLOCKED", "USER_TLS", "USER_PULL")) {
            CoreV1SecretOperations scoped = ops.withPolicy(s -> purpose);
            Assertions.assertThatThrownBy(() -> scoped.reveal("demo", "api-key")).hasMessageContaining("不允许");
            if (!purpose.startsWith("USER_")) {
                Assertions.assertThatThrownBy(() -> scoped.create(detail)).hasMessageContaining("受保护");
                Assertions.assertThatThrownBy(() -> scoped.update(detail)).hasMessageContaining("受保护");
                Assertions.assertThatThrownBy(() -> scoped.delete("demo", "api-key")).hasMessageContaining("受保护");
            }
        }
    }

    @Test void mergePreservesUnspecifiedBinaryDataAndRejectsStaleOrMaskedWrites() {
        Secret source = secret("other");
        source.getMetadata().setResourceVersion("5");
        source.setData(Map.of("bin", "/w==", "remove", PRIVATE));
        SecretDTO input = new SecretDTO();
        input.setResourceVersion("5");
        input.setType(source.getType());
        input.setRemovedKeys(List.of("remove"));
        input.setData(Map.of("changed", "new"));
        Secret updated = CoreV1SecretOperations.merge(source, input);
        assertThat(updated.getData()).containsOnlyKeys("bin").containsEntry("bin", "/w==");
        assertThat(updated.getStringData()).containsOnlyKeys("changed");
        input.setResourceVersion("4");
        Assertions.assertThatThrownBy(() -> CoreV1SecretOperations.merge(source, input))
                .hasMessageContaining("刷新");
        input.setResourceVersion("5");
        input.setData(Map.of("changed", "******"));
        Assertions.assertThatThrownBy(() -> CoreV1SecretOperations.merge(source, input))
                .hasMessageContaining("掩码");
    }
}

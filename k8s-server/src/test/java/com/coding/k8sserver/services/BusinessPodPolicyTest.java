package com.coding.k8sserver.services;

import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ManagedResourceGuard;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BusinessPodPolicyTest {
    private final KubernetesClient client = mock();
    private final NonNamespaceOperation<Secret, SecretList, Resource<Secret>> namespace = mock();

    @org.junit.jupiter.api.BeforeEach
    void setup() {
        MixedOperation<Secret, SecretList, Resource<Secret>> secrets = mock();
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("ns")).thenReturn(namespace);
    }
    private final KubernetesClientFactory clients = mock();
    private final CertificateIssuers issuers = mock();
    private final PlatformMiddlewareInstanceMapper instances = mock();
    private final PlatformAppDependencyMapper dependencies = mock();
    private final BusinessCredentials policy = new BusinessCredentials(clients, issuers, mock(CertificateAccess.class), instances, dependencies,
            new ManagedResourceGuard("platform-system"));
    private final AppExecutionContext app = new AppExecutionContext("app", "t", "cluster", "ns", "alloc", "uid");

    private Secret secret(String name, String type) {
        var secret = new SecretBuilder().withType(type).withNewMetadata().withNamespace("ns").withName(name).endMetadata().build();
        Resource<Secret> resource = mock();
        when(namespace.withName(name)).thenReturn(resource);
        when(resource.get()).thenReturn(secret);
        return secret;
    }

    private PodSpec submit(String yaml) {
        var spec = Serialization.unmarshal(yaml, PodSpec.class);
        BusinessPodPolicy.enforce(spec, "ns", client, policy.scope("cluster", null));
        return spec;
    }

    @Test void defaultKeepsPullSecretsWithoutToken() {
        secret("platform-registry-pull", "kubernetes.io/dockerconfigjson");
        var spec = submit("serviceAccountName: default\nautomountServiceAccountToken: true\nimagePullSecrets: [{name: platform-registry-pull}]");
        assertThat(spec.getAutomountServiceAccountToken()).isFalse();
        assertThat(spec.getImagePullSecrets().getFirst().getName()).isEqualTo("platform-registry-pull");
    }

    @Test void rejectsBothAccountFieldsAndExplicitToken() {
        for (String field : List.of("serviceAccount", "serviceAccountName"))
            assertThatThrownBy(() -> submit(field + ": privileged")).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> submit("volumes: [{name: v, projected: {sources: [{serviceAccountToken: {path: tok}}]}}]"))
                .hasMessageContaining("投射");
    }

    @Test void checksContainersInitAndEveryProjection() {
        secret("db", "Opaque");
        secret("tls", "kubernetes.io/tls");
        secret("registry", "kubernetes.io/dockerconfigjson");
        secret("legacy", "kubernetes.io/service-account-token");
        submit("containers: [{name: app, envFrom: [{secretRef: {name: db}}]}]\nvolumes: [{name: files, secret: {secretName: tls}}]");
        assertThatThrownBy(() -> submit("initContainers: [{name: init, envFrom: [{secretRef: {name: tls}}]}]"))
                .hasMessageContaining("initContainers");
        assertThatThrownBy(() -> submit("containers: [{name: a}, {name: side, env: [{name: P, valueFrom: {secretKeyRef: {name: registry, key: token}}}]}]"))
                .hasMessageContaining("side");
        assertThatThrownBy(() -> submit("volumes: [{name: v, projected: {sources: [{secret: {name: db}}, {secret: {name: legacy}}]}}]"))
                .hasMessageContaining("projected");
        assertThatThrownBy(() -> submit("volumes: [{name: v, csi: {driver: demo, nodePublishSecretRef: {name: db}}}]"))
                .hasMessageContaining("CSI");
        assertThatThrownBy(() -> submit("imagePullSecrets: [{name: db}]")).hasMessageContaining("imagePullSecrets");
    }

    @Test void signingKeysCannotBeUsedAsBusinessTlsOrOpaque() {
        when(clients.getAdminClient("cluster")).thenReturn(client);
        when(issuers.signingKeys(client, "ns")).thenReturn(Set.of("sign", "sign2"));
        secret("sign", "kubernetes.io/tls");
        secret("sign2", "Opaque");
        for (String name : List.of("sign", "sign2"))
            assertThatThrownBy(() -> submit("volumes: [{name: v, secret: {secretName: " + name + "}}]"))
                    .isInstanceOf(CloudPlatformException.class);
    }

    @Test void replaySecuresEveryTemplateWithoutLosingOtherFields() {
        String doc = """
                apiVersion: apps/v1
                kind: Deployment
                metadata: {namespace: ns, name: app}
                spec:
                  template:
                    spec:
                      containers: [{name: web, image: nginx}]
                      dnsPolicy: ClusterFirst
                """;
        String yaml = doc + "---\n" + doc.replace("Deployment", "StatefulSet");
        String guarded = BusinessPodPolicy.manifest(yaml, app, client, policy);
        assertThat(ManifestApplier.parse(guarded)).hasSize(2).allSatisfy(item -> {
            assertThat((Object) item.get("spec", "template", "spec", "automountServiceAccountToken")).isEqualTo(false);
            assertThat((Object) item.get("spec", "template", "spec", "dnsPolicy")).isEqualTo("ClusterFirst");
        });
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(doc.replace("dnsPolicy: ClusterFirst", "serviceAccountName: ops"), app, client, policy))
                .hasMessageContaining("default");
    }

    @Test void dependencyNeedsCurrentRegistrationAndExactOwner() {
        var row = new PlatformMiddlewareInstance();
        row.setId("id");
        row.setName("cache");
        row.setTenantId("t");
        row.setNamespace("store");
        row.setCode("redis");
        when(instances.selectByCluster("cluster", null)).thenReturn(List.of(row));
        var dep = new PlatformAppDependency();
        dep.setDepKey("redis");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("id");
        when(dependencies.selectByApp("app")).thenReturn(List.of(dep));
        String target = "mwdep-app-redis-cache-credentials";
        var copy = secret(target, "Opaque");
        copy.getMetadata().getLabels().put("platform.coding/managed-by", "app-dependency-secret");
        copy.getMetadata().getLabels().put("platform.coding/app-id", "app");
        copy.getMetadata().getAnnotations().put("platform.coding/dependency-source", "store/cache-credentials");
        assertThat(policy.scope("cluster", app).purpose(copy)).isEqualTo("DEPENDENCY");
        assertThat(policy.scope("cluster", null).purpose(copy)).isEqualTo("BLOCKED");
        when(dependencies.selectByApp("app")).thenReturn(List.of());
        assertThat(policy.scope("cluster", app).purpose(copy)).isEqualTo("BLOCKED");
        for (String code : List.of("mysql", "elasticsearch", "milvus", "rabbitmq"))
            assertThat(BusinessCredentials.businessAccount(code)).isFalse();
    }

    @Test void restrictsDirectVolumesIncludingReplayedTemplatesButNotPvc() {
        for (var type : List.of("hostPath", "csi", "nfs")) {
            String volume = "volumes: [{name: data, " + type + ": {}}]";
            assertThatThrownBy(() -> submit(volume)).hasMessageContaining("volumes[data]." + type);
            String manifest = "apiVersion: apps/v1\nkind: Deployment\nmetadata: {name: demo, namespace: ns}\n"
                    + "spec:\n  template:\n    spec:\n      " + volume;
            assertThatThrownBy(() -> BusinessPodPolicy.manifest(manifest, app, client, policy))
                    .hasMessageContaining("volumes[data]." + type);
        }
        assertThat(submit("volumes: [{name: data, persistentVolumeClaim: {claimName: nfs-csi-data}}]")
                .getVolumes()).hasSize(1);
    }

    @Test void rejectsExternalServiceInApplicationHistory() {
        for (var field : List.of("type: LoadBalancer", "externalIPs: [192.0.2.1]", "type: NodePort, ports: [{port: 80, nodePort: 20000}]")) {
            String yaml = "apiVersion: v1\nkind: Service\nmetadata: {name: demo, namespace: ns}\nspec: {" + field + "}";
            assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy)).isInstanceOf(CloudPlatformException.class);
        }
    }
}

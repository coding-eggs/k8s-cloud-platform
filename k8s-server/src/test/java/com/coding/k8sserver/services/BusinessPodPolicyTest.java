package com.coding.k8sserver.services;

import com.coding.common.security.RestrictedResourceAccess;
import io.fabric8.kubernetes.client.dsl.ServiceResource;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证业务 Pod 的资源和调度约束。 */
class BusinessPodPolicyTest {
    private final KubernetesClient client = mock();
    private final NonNamespaceOperation<Secret, SecretList, Resource<Secret>> namespace = mock();

    @BeforeEach
    void setup() {
        MixedOperation<Secret, SecretList, Resource<Secret>> secrets = mock();
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("ns")).thenReturn(namespace);
    }
    private final KubernetesClientFactory clients = mock();
    private final CertificateIssuers issuers = mock();
    private final PlatformMiddlewareInstanceMapper instances = mock();
    private final PlatformAppDependencyMapper dependencies = mock();
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final RestrictedResourceAccess restricted = mock();
    private final CertificateAccess certificates = mock();
    private final BusinessCredentials policy = new BusinessCredentials(clients, issuers, certificates, instances, dependencies,
            new ManagedResourceGuard("platform-system"), allocations, JsonMapper.builder().build(), restricted);
    private final AppExecutionContext app = new AppExecutionContext("app", "t", "cluster", "ns", "alloc", "uid");

    private Secret secret(String name, String type) {
        Secret secret =
                new SecretBuilder().withType(type).withNewMetadata().withNamespace("ns").withName(name).endMetadata().build();
        Resource<Secret> resource = mock();
        when(namespace.withName(name)).thenReturn(resource);
        when(resource.get()).thenReturn(secret);
        return secret;
    }

    private PodSpec submit(String yaml) {
        PodSpec spec = Serialization.unmarshal(yaml, PodSpec.class);
        BusinessPodPolicy.enforce(spec, "ns", client, policy.scope("cluster", null));
        return spec;
    }

    @Test void defaultKeepsPullSecretsWithoutToken() {
        secret("platform-registry-pull", "kubernetes.io/dockerconfigjson");
        PodSpec spec =
                submit("serviceAccountName: default\nautomountServiceAccountToken: true\nimagePullSecrets: [{name: platform-registry-pull}]");
        assertThat(spec.getAutomountServiceAccountToken()).isFalse();
        assertThat(spec.getImagePullSecrets().getFirst().getName()).isEqualTo("platform-registry-pull");
    }

    @Test void rejectsBothAccountFieldsAndExplicitToken() {
        for (String field : List.of("serviceAccount", "serviceAccountName")) {
            assertThatThrownBy(() -> submit(field + ": privileged")).isInstanceOf(CloudPlatformException.class);
        }
        assertThatThrownBy(() -> submit("volumes: [{name: v, projected: {sources: [{serviceAccountToken: {path: tok}}]}}]"))
                .hasMessageContaining("投射");
    }

    @Test void checksContainersInitAndEveryProjection() {
        secret("db", "Opaque");
        secret("tls", "kubernetes.io/tls");
        secret("platform-registry-pull", "kubernetes.io/dockerconfigjson");
        secret("legacy", "kubernetes.io/service-account-token");
        submit("containers: [{name: app, envFrom: [{secretRef: {name: db}}]}]\nvolumes: [{name: files, secret: {secretName: tls}}]");
        assertThatThrownBy(() -> submit("initContainers: [{name: init, envFrom: [{secretRef: {name: legacy}}]}]"))
                .hasMessageContaining("initContainers");
        assertThatThrownBy(() -> submit("containers: [{name: a}, {name: side, env: [{name: P, valueFrom: {secretKeyRef: {name: platform-registry-pull, key: token}}}]}]"))
                .hasMessageContaining("side");
        assertThatThrownBy(() -> submit("volumes: [{name: v, projected: {sources: [{secret: {name: db}}, {secret: {name: legacy}}]}}]"))
                .hasMessageContaining("projected");
        assertThatThrownBy(() -> submit("volumes: [{name: v, csi: {driver: demo, nodePublishSecretRef: {name: db}}}]"))
                .hasMessageContaining("CSI");
        assertThatThrownBy(() -> submit("imagePullSecrets: [{name: db}]")).hasMessageContaining("imagePullSecrets");
    }

    @Test
    void existingApiKeyCanBeSelectedAndInjectedButIsRecheckedOnRelease() {
        Secret source = secret("openai-apikey", "bootstrap.kubernetes.io/token");
        source.setData(Map.of("api-key", "ZHVtbXk="));
        String yaml = """
                apiVersion: apps/v1
                kind: Deployment
                metadata: {namespace: ns, name: demo}
                spec:
                  template:
                    spec:
                      containers:
                      - name: app
                        env:
                        - name: OPENAI_API_KEY
                          valueFrom: {secretKeyRef: {name: openai-apikey, key: api-key}}
                """;
        // 列表、预检、发布和独立工作负载均应允许同一业务键，清单只保留引用。
        assertThat(policy.namespaceScope("cluster", "t").purpose(source)).isEqualTo("REFERENCE");
        for (boolean preview : List.of(true, false)) {
            assertThat(BusinessPodPolicy.manifest(yaml, app, client, policy, preview))
                    .contains("OPENAI_API_KEY", "secretKeyRef", "openai-apikey", "api-key")
                    .doesNotContain("ZHVtbXk=");
        }
        submit("initContainers: [{name: init, env: [{name: API_KEY, valueFrom: {secretKeyRef: {name: openai-apikey, key: api-key}}}]}]");
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml.replace("key: api-key", "key: missing"), app, client, policy))
                .hasMessageContaining("缺少键 missing");
        // 即使仍有原来的业务键，也不能使用后来混入引导凭据的对象。
        source.setData(Map.of("api-key", "ZHVtbXk=", "token-secret", "ZHVtbXk="));
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy))
                .hasMessageContaining("OPENAI_API_KEY").hasMessageContaining("Opaque").hasMessageNotContaining("ZHVtbXk=");
    }

    @Test
    void userSecretsCanBeInjectedAndMountedInTheSamePod() {
        // 同一 Secret 可用于单键、整组、普通卷和投射卷。只有仓库凭据可额外用于拉取。
        Map<String, String> types = Map.of(
                "Opaque", "GENERAL", "kubernetes.io/basic-auth", "GENERAL", "kubernetes.io/ssh-auth", "GENERAL",
                "example.com/api-key", "REFERENCE", "bootstrap.kubernetes.io/token", "REFERENCE",
                "kubernetes.io/tls", "USER_TLS", "kubernetes.io/dockerconfigjson", "USER_PULL",
                "kubernetes.io/dockercfg", "USER_PULL");
        String spec = """
                containers: [{name: app, env: [{name: KEY, valueFrom: {secretKeyRef: {name: own, key: token}}}]}]
                initContainers: [{name: init, envFrom: [{secretRef: {name: own}}]}]
                volumes:
                  - {name: files, secret: {secretName: own}}
                  - {name: bundled, projected: {sources: [{secret: {name: own}}]}}
                """;
        for (Map.Entry<String, String> entry : types.entrySet()) {
            Secret source = secret("own", entry.getKey());
            source.setData(Map.of("token", "ZHVtbXk="));
            assertThat(policy.namespaceScope("cluster", "t").purpose(source)).as(entry.getKey()).isEqualTo(entry.getValue());
            submit(spec);
            String withPull = spec + "imagePullSecrets: [{name: own}]";
            if ("USER_PULL".equals(entry.getValue())) {
                submit(withPull);
            } else {
                assertThatThrownBy(() -> submit(withPull)).hasMessageContaining("imagePullSecrets");
            }
        }
    }

    @Test
    void protectedTypesAndManagedSecretsCannotBeInjectedOrMounted() {
        // 未知类型只开放自建对象，凭据归属和系统专用类型始终优先。
        secret("sa", "kubernetes.io/service-account-token");
        secret("release", "helm.sh/release.v1");
        secret("managed", "example.com/custom").getMetadata().setLabels(Map.of("platform.coding/managed", "true"));
        secret("registry", "kubernetes.io/dockerconfigjson").getMetadata().setLabels(Map.of("platform.coding/managed-by", "registry"));
        secret("tenant-pull", "kubernetes.io/dockerconfigjson").getMetadata()
                .setLabels(Map.of(KubernetesClientFactory.MANAGED_BY_LABEL, KubernetesClientFactory.MANAGED_BY_VALUE));
        secret("platform-registry-pull", "kubernetes.io/dockerconfigjson");
        for (String name : List.of("sa", "release", "managed", "registry", "tenant-pull", "platform-registry-pull")) {
            assertThatThrownBy(() -> submit("containers: [{name: app, envFrom: [{secretRef: {name: " + name + "}}]}]"))
                    .hasMessageContaining("envFrom");
            assertThatThrownBy(() -> submit("volumes: [{name: v, secret: {secretName: " + name + "}}]"))
                    .hasMessageContaining("volumes");
        }
        submit("imagePullSecrets: [{name: registry}, {name: tenant-pull}, {name: platform-registry-pull}]");
    }

    @Test
    void issuedCertificatesRemainMountOnlyEvenWithoutPlatformLabels() {
        // 证书管理器可能只写关联注解，必须核对证书对象，不能误认为用户自建 TLS。
        KubernetesClient reader = mock();
        MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>> resources = mock();
        NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>> scoped = mock();
        when(certificates.target("cluster", "ns", null))
                .thenReturn(new CertificateAccess.Scope(reader, "cluster", "ns", "uid", null, null));
        GenericKubernetesResource certificate = Serialization.unmarshal("""
                metadata: {name: web, namespace: ns}
                spec: {secretName: web-tls, isCA: false}
                """, GenericKubernetesResource.class);
        GenericKubernetesResourceList listed = new GenericKubernetesResourceList();
        listed.setItems(List.of(certificate));
        when(reader.genericKubernetesResources(CertificateManagement.CERT)).thenReturn(resources);
        when(resources.inNamespace("ns")).thenReturn(scoped);
        when(scoped.list()).thenReturn(listed);
        Secret source = secret("web-tls", "kubernetes.io/tls");
        source.getMetadata().setAnnotations(Map.of("cert-manager.io/certificate-name", "web"));
        for (String owner : List.of("", "cert-manager")) {
            if (!owner.isEmpty()) {
                source.getMetadata().setLabels(Map.of("platform.coding/managed-by", owner));
            }
            assertThat(policy.scope("cluster", null).purpose(source)).isEqualTo("TLS");
            submit("volumes: [{name: cert, secret: {secretName: web-tls}}]");
            assertThatThrownBy(() -> submit("containers: [{name: app, envFrom: [{secretRef: {name: web-tls}}]}]"))
                    .hasMessageContaining("envFrom");
        }
        source.getMetadata().setAnnotations(Map.of("cert-manager.io/certificate-name", "other"));
        assertThat(policy.scope("cluster", null).purpose(source)).isEqualTo("BLOCKED");
    }

    @Test
    void bootstrapTokensAndManagedObjectsNeverBecomeBusinessKeys() {
        String type = "bootstrap.kubernetes.io/token";
        BusinessCredentials.Scope scope = policy.namespaceScope("cluster", "t");
        Secret source = secret("business-key", type);
        for (String key : List.of("token-id", "token-secret", "usage-bootstrap-authentication",
                "usage-bootstrap-signing", "auth-extra-groups")) {
            source.setData(Map.of(key, "ZHVtbXk=", "business", "ZHVtbXk="));
            assertThat(scope.purpose(source)).isEqualTo("BLOCKED");
        }
        source.setData(Map.of("business", "ZHVtbXk="));
        assertThat(scope.purpose(new SecretBuilder(source).editMetadata().withNamespace("kube-system")
                .endMetadata().build())).isEqualTo("BLOCKED");
        assertThat(scope.purpose(new SecretBuilder(source).editMetadata().withName("bootstrap-token-abcdef")
                .endMetadata().build())).isEqualTo("BLOCKED");
        source.getMetadata().setLabels(Map.of("platform.coding/managed-by", "app-dependency-secret"));
        assertThat(scope.purpose(source)).isEqualTo("BLOCKED");
        source.getMetadata().setLabels(Map.of("platform.coding/app", "other"));
        assertThat(policy.scope("cluster", app).purpose(source)).isEqualTo("BLOCKED");
        source.getMetadata().setLabels(Map.of());
        source.getMetadata().setOwnerReferences(List.of(new OwnerReferenceBuilder().withKind("Job").build()));
        assertThat(scope.purpose(source)).isEqualTo("BLOCKED");
    }

    @Test void signingKeysCannotBeUsedAsBusinessCredentials() {
        when(clients.getAdminClient("cluster")).thenReturn(client);
        when(issuers.signingKeys(client, "ns")).thenReturn(Set.of("sign", "sign2", "sign3"));
        secret("sign", "kubernetes.io/tls");
        secret("sign2", "Opaque");
        Secret legacy = secret("sign3", "bootstrap.kubernetes.io/token");
        legacy.setData(Map.of("api-key", "ZHVtbXk="));
        assertThat(policy.namespaceScope("cluster", "t").purpose(legacy)).isEqualTo("BLOCKED");
        for (String name : List.of("sign", "sign2")) {
            assertThatThrownBy(() -> submit("volumes: [{name: v, secret: {secretName: " + name + "}}]"))
                    .isInstanceOf(CloudPlatformException.class);
        }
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
        PlatformMiddlewareInstance row = new PlatformMiddlewareInstance();
        row.setId("id");
        row.setName("cache");
        row.setTenantId("t");
        row.setNamespace("store");
        row.setAllocationId("source");
        bind("store", "source");
        row.setCode("redis");
        when(instances.selectByCluster("cluster", null)).thenReturn(List.of(row));
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setDepKey("redis");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("id");
        when(dependencies.selectByApp("app")).thenReturn(List.of(dep));
        String target = "mwdep-app-redis-cache-credentials";
        // 首发预览尚无副本，只核对源端键，不创建 Secret。
        NonNamespaceOperation<Secret, SecretList, Resource<Secret>> store = mock();
        Resource<Secret> source = mock();
        Resource<Secret> empty = mock();
        when(client.secrets().inNamespace("store")).thenReturn(store);
        when(store.withName("cache-credentials")).thenReturn(source);
        when(source.get()).thenReturn(new SecretBuilder().withNewMetadata().withName("cache-credentials")
                .withNamespace("store").endMetadata().withType("Opaque").addToData("password", "eA==").build());
        when(namespace.withName(target)).thenReturn(empty);
        policy.scope("cluster", app).preview().require(client,"ns",target,BusinessCredentials.Use.ENV,"env","password");
        verify(empty).get();
        verifyNoMoreInteractions(empty);
        assertThatThrownBy(() -> policy.scope("cluster", app).require(client,"ns",target,BusinessCredentials.Use.ENV,"env","password"))
                .hasMessageContaining("不存在");
        Secret copy = secret(target, "Opaque");
        copy.getMetadata().getLabels().put("platform.coding/managed-by", "app-dependency-secret");
        copy.getMetadata().getLabels().put("platform.coding/app-id", "app");
        copy.getMetadata().getAnnotations().put("platform.coding/dependency-source", "store/cache-credentials");
        assertThat(policy.scope("cluster", app).purpose(copy)).isEqualTo("DEPENDENCY");
        assertThat(policy.scope("cluster", null).purpose(copy)).isEqualTo("BLOCKED");
        when(dependencies.selectByApp("app")).thenReturn(List.of());
        assertThat(policy.scope("cluster", app).purpose(copy)).isEqualTo("BLOCKED");
    }

    @Test void previewChecksExactlyTheConnectionKeysThatReleaseWillMirror() {
        PlatformMiddlewareInstance row = new PlatformMiddlewareInstance();
        row.setId("id");
        row.setName("pg");
        row.setTenantId("t");
        row.setNamespace("store");
        row.setAllocationId("source");
        row.setCode("postgresql");
        bind("store", "source");
        when(instances.selectByCluster("cluster", null)).thenReturn(List.of(row));
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setDepKey("db");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("id");
        when(dependencies.selectByApp("app")).thenReturn(List.of(dep));
        String target = "mwdep-app-db-pg-app";
        NonNamespaceOperation<Secret, SecretList, Resource<Secret>> store = mock();
        Resource<Secret> source = mock();
        when(client.secrets().inNamespace("store")).thenReturn(store);
        when(store.withName("pg-app")).thenReturn(source);
        Secret credential = new SecretBuilder().withNewMetadata().withName("pg-app").withNamespace("store")
                .endMetadata().withType("Opaque").addToData("password", "eA==").build();
        when(source.get()).thenReturn(credential);
        when(namespace.withName(target)).thenReturn(mock(Resource.class));
        assertThatThrownBy(() -> policy.scope("cluster", app).preview()
                .require(client, "ns", target, BusinessCredentials.Use.ENV, "env", "password"))
                .hasMessageContaining("缺少连接键 username");

        credential.getData().put("username", "eA==");
        credential.getData().put("operator-only", "eA==");
        BusinessCredentials.Scope preview = policy.scope("cluster", app).preview();
        preview.require(client, "ns", target, BusinessCredentials.Use.ENV, "envFrom");
        assertThatThrownBy(() -> preview.require(client, "ns", target, BusinessCredentials.Use.ENV, "env", "operator-only"))
                .isInstanceOf(CloudPlatformException.class);
        row.setTenantId("other");
        assertThatThrownBy(() -> policy.scope("cluster", app).preview()
                .require(client, "ns", target, BusinessCredentials.Use.ENV, "env", "password"))
                .isInstanceOf(CloudPlatformException.class);
    }

    private void bind(String ns, String id) {
        PlatformTenantNamespace binding = new PlatformTenantNamespace();
        binding.setId(id);
        binding.setNamespaceUid("uid");
        when(allocations.selectByTenantClusterNs("t", "cluster", ns)).thenReturn(binding);
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces = mock();
        Resource<Namespace> namespace = mock();
        when(clients.getAdminClient("cluster")).thenReturn(client);
        when(client.namespaces()).thenReturn(namespaces);
        when(namespaces.withName(ns)).thenReturn(namespace);
        when(namespace.get()).thenReturn(
                new NamespaceBuilder().withNewMetadata().withUid("uid").endMetadata().build());
    }

    @Test void applicationAndInitCanUseTheBoundInstancesConnectionKeys() {
        PlatformMiddlewareInstance row = new PlatformMiddlewareInstance();
        row.setId("instance");
        row.setTenantId("t");
        row.setNamespace("ns");
        row.setAllocationId("alloc");
        row.setName("mw-example");
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("instance");
        dep.setDepKey("db");
        when(instances.selectByCluster("cluster", null)).thenReturn(List.of(row));
        when(dependencies.selectByApp("app")).thenReturn(List.of(dep));
        for (Map.Entry<String, String> entry : Map.of("mysql","root", "elasticsearch","elastic", "rabbitmq","password",
                "redis","password", "postgresql","username", "milvus","password").entrySet()) {
            row.setCode(entry.getKey());
            row.setSpecJson("{\"authEnabled\":true}");
            String name = AppDependencySecretRequestDTO.credentialName(row.getCode(), row.getName(), true);
            Secret live = secret(name, "Opaque");
            live.setData(Map.of(entry.getValue(), "dGVzdA==", "operator","eA=="));
            BusinessCredentials.Scope scope = policy.scope("cluster", app);
            PodSpec spec = Serialization.unmarshal("containers: [{name: api, env: [{name: DB, valueFrom: {secretKeyRef: {name: "
                    + name + ", key: " + entry.getValue() + "}}}]}]", PodSpec.class);
            BusinessPodPolicy.enforce(spec, "ns", client, scope);
            assertThatThrownBy(() -> scope.require(client,"ns",name,BusinessCredentials.Use.ENV,"env","operator"))
                    .hasMessageContaining("按键");
            assertThatThrownBy(() -> scope.require(client,"ns",name,BusinessCredentials.Use.ENV,"envFrom"))
                    .hasMessageContaining("按键");
            row.setAllocationId("stale");
            assertThatThrownBy(() -> BusinessPodPolicy.enforce(spec, "ns", client, policy.scope("cluster", app)))
                    .isInstanceOf(CloudPlatformException.class);
            row.setAllocationId("alloc");
            when(dependencies.selectByApp("app")).thenReturn(List.of());
            assertThatThrownBy(() -> BusinessPodPolicy.enforce(spec, "ns", client, policy.scope("cluster", app)))
                    .isInstanceOf(CloudPlatformException.class);
            when(dependencies.selectByApp("app")).thenReturn(List.of(dep));
        }
    }

    @Test void workloadMayUseItsOwnConnectionAndOrdinaryMwNamesAreNotReserved() {
        PlatformMiddlewareInstance row = new PlatformMiddlewareInstance();
        row.setName("mw-es");
        row.setNamespace("ns");
        row.setTenantId("t");
        row.setCode("elasticsearch");
        row.setAllocationId("alloc");
        bind("ns", "alloc");
        when(instances.selectByCluster("cluster", null)).thenReturn(List.of(row));
        BusinessCredentials.Scope scope = policy.namespaceScope("cluster", "t");
        assertThat(scope.purpose(secret("mw-config", "Opaque"))).isEqualTo("GENERAL");
        Secret live = secret("mw-es-es-elastic-user", "Opaque");
        live.setData(Map.of("elastic", "eA=="));
        scope.require(client, "ns", "mw-es-es-elastic-user", BusinessCredentials.Use.ENV, "env", "elastic");
        assertThat(policy.namespaceScope("cluster", "other").purpose(live)).isEqualTo("BLOCKED");
    }

    @Test
    void standaloneVolumesRecheckTheOperatorWithoutGrantingSecretOrAccountAccess() {
        String volumes = """
                volumes:
                - {name: data, hostPath: {path: /movie}}
                - {name: backup, nfs: {server: storage, path: /export}}
                - {name: inline, csi: {driver: demo}}
                """;
        when(restricted.canManage()).thenReturn(true, false);
        // 同一份模板共用本次授权，下一次提交重新检查。
        PodSpec spec = Serialization.unmarshal(volumes, PodSpec.class);
        BusinessPodPolicy.enforce(spec, "ns", client, policy.namespaceScope("cluster", "t"));
        assertThat(spec.getVolumes()).hasSize(3);
        assertThat(spec.getAutomountServiceAccountToken()).isFalse();
        verify(restricted).canManage();
        assertThatThrownBy(() -> BusinessPodPolicy.enforce(spec, "ns", client, policy.namespaceScope("cluster", "t")))
                .hasMessageContaining("volumes[data].hostPath");
        // 允许内联 CSI 不包括向驱动传凭据，也不开放专用服务账号。
        when(restricted.canManage()).thenReturn(true);
        assertThatThrownBy(() -> submit("volumes: [{name: v, csi: {driver: demo, nodePublishSecretRef: {name: db}}}]"))
                .hasMessageContaining("不能向 CSI 驱动传递凭据");
        assertThatThrownBy(() -> submit("serviceAccountName: privileged")).hasMessageContaining("default ServiceAccount");
    }

    @Test
    void appVolumesAndExposureShareOneCheckPerManifestButNotAcrossPreviewAndApply() {
        String manifest = """
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: demo, namespace: ns}
                spec:
                  template:
                    spec:
                      volumes:
                      - {name: data, hostPath: {path: /movie}}
                      - {name: backup, hostPath: {path: /movie-1}}
                      - {name: shared, nfs: {server: storage, path: /export}}
                      - {name: inline, csi: {driver: demo.csi.io}}
                ---
                apiVersion: v1
                kind: Service
                metadata: {name: demo, namespace: ns}
                spec: {type: LoadBalancer, externalIPs: [192.0.2.1]}
                """;
        when(restricted.canManage()).thenReturn(true, false, true);
        // 应用预览保留卷和外部地址，仍禁止自动挂载 SA 令牌。
        assertThat(BusinessPodPolicy.manifest(manifest, app, client, policy, true))
                .contains("/movie", "/movie-1", "/export", "demo.csi.io", "LoadBalancer", "192.0.2.1",
                        "automountServiceAccountToken: false");
        verify(restricted).canManage();
        // 预览成功后撤权，实际写入必须重新判断。
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(manifest, app, client, policy))
                .hasMessageContaining("volumes[data].hostPath").hasMessageNotContaining("平台视图");
        // 恢复授权后重新下发，仍使用原来的挂载路径。
        assertThat(BusinessPodPolicy.manifest(manifest, app, client, policy)).contains("/movie-1", "/export");
        verify(restricted, times(3)).canManage();
    }

    @Test void restrictsDirectVolumesIncludingReplayedTemplatesButNotPvc() {
        for (String type : List.of("hostPath", "csi", "nfs")) {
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

    @Test void retainsOldNodePortOnlyForTheLiveServiceOwnedByThisApp() {
        MixedOperation<Service, ServiceList, ServiceResource<Service>> services = mock();
        NonNamespaceOperation<Service, ServiceList, ServiceResource<Service>> space = mock();
        ServiceResource<Service> service = mock();
        when(client.services()).thenReturn(services);
        when(services.inNamespace("ns")).thenReturn(space);
        when(space.withName("demo")).thenReturn(service);
        Service live = new ServiceBuilder().withNewMetadata().withName("demo").withNamespace("ns")
                .addToLabels("platform.coding/app", "app").endMetadata()
                .withNewSpec().withType("NodePort").addNewPort().withPort(80).withNodePort(20000)
                .endPort().endSpec().build();
        when(service.get()).thenReturn(live);
        String yaml = "apiVersion: v1\nkind: Service\nmetadata: {name: demo, namespace: ns}\n"
                + "spec: {type: NodePort, ports: [{port: 80, nodePort: 20000}]}";
        BusinessPodPolicy.manifest(yaml, app, client, policy);
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml.replace("20000", "20001"), app, client, policy))
                .hasMessageContaining("30000");
        live.getMetadata().getLabels().put("platform.coding/app", "other");
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy)).hasMessageContaining("30000");
        when(service.get()).thenReturn(null);
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy)).hasMessageContaining("30000");
        verifyNoInteractions(restricted);
    }

    @Test void rejectsExternalServiceInApplicationHistory() {
        for (String field : List.of("type: LoadBalancer", "externalIPs: [192.0.2.1]")) {
            String yaml = "apiVersion: v1\nkind: Service\nmetadata: {name: demo, namespace: ns}\nspec: {" + field + "}";
            assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy)).isInstanceOf(CloudPlatformException.class);
        }
    }

    /** 无需改写的清单保留原文。范围内的两个端点及非 NodePort 服务均不触发线上查询。 */
    @Test
    void keepsOriginalYamlAndSkipsUnnecessaryServiceLookups() {
        String yaml = """
                # 保留原有注释、顺序与空行
                apiVersion: v1
                kind: Service
                metadata: {name: web, namespace: ns}
                spec:
                  type: NodePort
                  ports: [{port: 80, nodePort: 30000}, {port: 81, nodePort: 32767}]
                ---
                apiVersion: v1
                kind: Service
                metadata: {name: other, namespace: ns}
                spec: {type: ClusterIP, ports: [{port: 80}]}
                ---
                apiVersion: v1
                kind: Service
                metadata: {name: empty, namespace: ns}
                ---
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: web, namespace: ns}
                spec: {template: {spec: {automountServiceAccountToken: false}}}
                """;
        assertThat(BusinessPodPolicy.manifest(yaml, app, client, policy)).isEqualTo(yaml);
        verify(client, never()).services();
        verifyNoInteractions(restricted);
    }

    /** 外部地址权限先于端口分配检查，缺失端口不能通过查询旧 Service 补齐。 */
    @Test
    void exposureIsCheckedBeforeRequiringAnAssignedPort() {
        String yaml = """
                apiVersion: v1
                kind: Service
                metadata: {name: web, namespace: ns}
                spec: {type: NodePort, externalIPs: [192.0.2.1], ports: [{port: 80}]}
                """;
        when(restricted.canManage()).thenReturn(false, true);
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy, true))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("externalIPs");
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("缺少平台分配的 NodePort");
        verify(client, never()).services();
    }

    /** 同一服务的每个越界端口都要按原次序核对，不同类型的线上服务不享受历史端口例外。 */
    @Test
    void checksEachOutOfRangeNodePortAgainstTheLiveService() {
        MixedOperation<Service, ServiceList, ServiceResource<Service>> services = mock();
        NonNamespaceOperation<Service, ServiceList, ServiceResource<Service>> space = mock();
        ServiceResource<Service> service = mock();
        when(client.services()).thenReturn(services);
        when(services.inNamespace("ns")).thenReturn(space);
        when(space.withName("web")).thenReturn(service);
        Service live = new ServiceBuilder().withNewMetadata().withName("web")
                .addToLabels("platform.coding/app", "app").endMetadata()
                .withNewSpec().withType("NodePort")
                .addNewPort().withPort(80).withNodePort(29999).endPort()
                .addNewPort().withPort(81).withNodePort(32768).endPort().endSpec().build();
        when(service.get()).thenReturn(live);
        String yaml = """
                apiVersion: v1
                kind: Service
                metadata: {name: web, namespace: ns}
                spec: {type: NodePort, ports: [{port: 80, nodePort: 29999}, {port: 81, nodePort: 32768}]}
                """;
        assertThat(BusinessPodPolicy.manifest(yaml, app, client, policy, true)).isEqualTo(yaml);
        verify(service, times(2)).get();
        live.getSpec().setType("LoadBalancer");
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(yaml, app, client, policy))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("30000");
        verify(service, times(3)).get();
    }

    /** 第一份模板发生改写，也必须继续校验后续对象，并按文档顺序报告首个错误。 */
    @Test
    void modifiedTemplateCannotSkipLaterResourcesOrChangeDenialOrder() {
        String first = """
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: first, namespace: ns}
                spec: {template: {spec: {automountServiceAccountToken: true}}}
                ---
                """;
        String invalid = """
                apiVersion: apps/v1
                kind: StatefulSet
                metadata: {name: second, namespace: other}
                """;
        String secret = "apiVersion: v1\nkind: Secret\nmetadata: {name: forbidden}\n";
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(first + invalid, app, client, policy))
                .hasMessageContaining("缺少 Pod 模板");
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(first + invalid + "spec: {template: {spec: {}}}",
                app, client, policy)).hasMessageContaining("命名空间不匹配");
        assertThatThrownBy(() -> BusinessPodPolicy.manifest(first + secret + "---\n" + invalid, app, client, policy))
                .hasMessageContaining("通过 Secret 管理");
    }
}

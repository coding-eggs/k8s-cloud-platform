package com.coding.k8sserver.controllers.cluster;

import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.kube.ManifestApplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.controller;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 使用实际执行入口和本地 Kubernetes 接口核实固定发布、跨命名空间 HPA 与写前复核。 */
class MetricsServerUninstallTest {
    private static final String RELEASE = "platform-metrics-server";
    private static final String NS = "kube-system";
    private static final String NAME = "metrics-server";
    private static final String API_NAME = "v1beta1.metrics.k8s.io";
    private static final Map<String, String> SELECTOR = Map.of(
            "app.kubernetes.io/name", NAME, "app.kubernetes.io/instance", RELEASE);
    private static final String CORE = "/api/v1/namespaces/kube-system/";
    private static final String SECRETS = CORE + "secrets";
    private static final String DEPLOYMENT = "/apis/apps/v1/namespaces/kube-system/deployments/metrics-server";
    private static final String SERVICE = CORE + "services/metrics-server";
    private static final String API = "/apis/apiregistration.k8s.io/v1/apiservices/" + API_NAME;
    private static final String HPA = "/apis/autoscaling/v2/horizontalpodautoscalers";
    private static final String RBAC = "/apis/rbac.authorization.k8s.io/v1/";
    private static final ComponentUninstallTarget TARGET = new ComponentUninstallTarget(NS, RELEASE, NAME, "3.14.0");
    private final HelmRunner helm = mock(HelmRunner.class);
    private final ComponentAuthorization authorization = mock(ComponentAuthorization.class);
    private KubernetesApiFixture api;
    private ComponentInstallController endpoint;
    private ComponentInstallRequestDTO request;

    @BeforeEach
    void setUp() throws IOException {
        api = new KubernetesApiFixture();
        prepareMetrics(api);
        endpoint = controller(helm, mock(ManifestApplier.class), api.client, authorization);
        request = new ComponentInstallRequestDTO();
        request.setAction("UNINSTALL");
        request.setComponentCode(NAME);
        request.setClusterId("c1");
        request.setReleases(List.of(TARGET.spec(Map.of())));
    }

    @AfterEach
    void close() {
        api.close();
    }

    /** 固定 Chart 按当前配方渲染的九个对象，集群级对象只有发布注解带命名空间。 */
    static void prepareMetrics(KubernetesApiFixture api) {
        history(api, List.of(secret(1, "superseded", "c1"), secret(2, "deployed", "c1")));
        api.get(DEPLOYMENT, resource("apps/v1", "Deployment", NAME, NS, RELEASE, "1"));
        api.get(SERVICE, resource("v1", "Service", NAME, NS, RELEASE, "1"));
        api.get(API, apiService("metrics.k8s.io", "v1beta1", NAME, NS, 443));
        api.get(CORE + "serviceaccounts/metrics-server", resource("v1", "ServiceAccount", NAME, NS, RELEASE, "1"));
        rbac(api, "ClusterRole", "system:metrics-server-aggregated-reader");
        rbac(api, "ClusterRole", "system:metrics-server");
        rbac(api, "ClusterRoleBinding", "metrics-server:system:auth-delegator");
        rbac(api, "ClusterRoleBinding", "system:metrics-server");
        rbac(api, "RoleBinding", "metrics-server-auth-reader");
        hpas(api, List.of());
    }

    private static void rbac(KubernetesApiFixture api, String kind, String name) {
        boolean local = "RoleBinding".equals(kind);
        String path = local ? "namespaces/kube-system/rolebindings/" : "ClusterRole".equals(kind)
                ? "clusterroles/" : "clusterrolebindings/";
        api.get(RBAC + path + name, resource("rbac.authorization.k8s.io/v1", kind, name,
                local ? NS : null, RELEASE, "1"));
    }

    private static Map<String, Object> resource(String version, String kind, String name, String ns,
                                                 String release, String revision) {
        Map<String, Object> meta = new LinkedHashMap<>(Map.of("name", name, "uid", "uid-" + kind + "-" + name,
                "resourceVersion", revision, "labels", Map.of("app.kubernetes.io/managed-by", "Helm"),
                "annotations", Map.of("meta.helm.sh/release-name", release, "meta.helm.sh/release-namespace", NS)));
        if (ns != null) {
            meta.put("namespace", ns);
        }
        Map<String, Object> object = new LinkedHashMap<>(Map.of("kind", kind, "apiVersion", version, "metadata", meta));
        if ("Deployment".equals(kind)) {
            object.put("spec", Map.of("template", Map.of("metadata", Map.of("labels", SELECTOR),
                    "spec", Map.of("serviceAccountName", NAME))));
        }
        if ("Service".equals(kind)) {
            object.put("spec", Map.of("selector", SELECTOR, "ports", List.of(Map.of("port", 443))));
        }
        return object;
    }

    /** 只替换一个元数据字段，确保同名重建、删除中等场景不会因其他字段缺失而提前失败。 */
    private static Map<String, Object> withMetadata(Map<String, Object> object, String key, String value) {
        Map<String, Object> copy = new LinkedHashMap<>(object);
        Map<String, Object> meta = new LinkedHashMap<>();
        if (object.get("metadata") instanceof Map<?, ?> fields) {
            fields.forEach((name, field) -> meta.put(name.toString(), field));
        }
        meta.put(key, value);
        copy.put("metadata", meta);
        return copy;
    }

    private static Map<String, Object> apiService(String group, String version, String name, String ns, int port) {
        Map<String, Object> object = resource("apiregistration.k8s.io/v1", "APIService", API_NAME, null, RELEASE, "1");
        object.put("spec", Map.of("group", group, "version", version,
                "service", Map.of("name", name, "namespace", ns, "port", port)));
        return object;
    }

    private static Map<String, Object> secret(int revision, String state, String cluster) {
        Map<String, Object> labels = Map.of("owner", "helm", "name", RELEASE, "status", state,
                "version", String.valueOf(revision), "platform.coding/managed", "true",
                "platform.coding/component", NAME, "platform.coding/cluster", cluster);
        return Map.of("apiVersion", "v1", "kind", "Secret", "type", "helm.sh/release.v1",
                "metadata", Map.of("namespace", NS, "name", "sh.helm.release.v1." + RELEASE + ".v" + revision,
                        "labels", labels, "uid", "uid-" + revision, "resourceVersion", "1"));
    }

    private static void history(KubernetesApiFixture api, List<?> secrets) {
        api.get(SECRETS, Map.of("kind", "SecretList", "apiVersion", "v1", "items", secrets));
    }

    static void hpas(KubernetesApiFixture api, List<?> items) {
        api.get(HPA, Map.of("kind", "HorizontalPodAutoscalerList", "apiVersion", "autoscaling/v2", "items", items));
    }

    static Map<String, Object> hpa(String namespace, String... types) {
        return Map.of("apiVersion", "autoscaling/v2", "kind", "HorizontalPodAutoscaler",
                "metadata", Map.of("name", "scaler", "namespace", namespace),
                "spec", Map.of("metrics", Stream.of(types).map(MetricsServerUninstallTest::metric).toList()));
    }

    private static Map<String, Object> metric(String type) {
        return switch (type) {
            case "Resource" -> Map.of("type", type, "resource", Map.of("name", "memory"));
            case "ContainerResource" -> Map.of("type", type,
                    "containerResource", Map.of("name", "cpu", "container", "app"));
            case "External", "Pods", "Object" -> Map.of("type", type, Character.toLowerCase(type.charAt(0))
                    + type.substring(1), Map.of("metric", Map.of("name", "requests")));
            case "mixed" -> Map.of("type", "Pods", "resource", Map.of("name", "cpu"));
            case "missing" -> Map.of("type", "External");
            case "emptyMetric" -> Map.of("type", "External", "external", Map.of());
            case "blankMetric" -> Map.of("type", "Pods", "pods", Map.of("metric", Map.of("name", " ")));
            case "duplicate" -> Map.of("type", "Object", "object", Map.of("metric", Map.of("name", "rps")),
                    "pods", Map.of("metric", Map.of("name", "rps")));
            default -> Map.of("type", type);
        };
    }

    private void confirm() {
        ComponentUninstallCheck check = endpoint.uninstallPreflight(request).getData();
        assertThat(check.blockReason()).isNull();
        assertThat(check.revision()).matches("[a-f0-9]{64}");
        verifyNoInteractions(helm);
        request.getReleases().getFirst().setValues(Map.of(
                "confirmRelease", RELEASE, "uninstallRevision", check.revision()));
    }

    private void blocked(String reason) {
        ComponentUninstallCheck check = endpoint.uninstallPreflight(request).getData();
        assertThat(check.blockReason()).isNotBlank().contains(reason).doesNotContain("private-", "https://", "127.0.0.1");
        assertThat(check.revision()).isNull();
        verifyNoInteractions(helm);
    }

    /** 纯自定义或外部指标不依赖资源指标服务，列表顺序变化也不能让已确认的版本失效。 */
    @ParameterizedTest
    @ValueSource(strings = {"none", "Pods", "Object", "External", "custom"})
    void removesOnlyTheConfirmedReleaseWhenResourceMetricsAreNotUsed(String type) {
        if (!"none".equals(type)) {
            hpas(api, List.of("custom".equals(type) ? hpa("tenant", "Pods", "Object", "External") : hpa("tenant", type)));
        }
        confirm();
        // 确认后新建的纯自定义指标 HPA 不应使已有确认失效。
        if ("custom".equals(type)) {
            hpas(api, List.of(hpa("tenant", "Pods", "Object", "External"), hpa("other", "Object")));
        }
        history(api, List.of(secret(2, "deployed", "c1"), secret(1, "superseded", "c1")));
        when(helm.uninstall(anyString(), eq(RELEASE), eq(NS))).thenReturn(new HelmResult(true, 0, "removed"));

        ComponentInstallResultDTO result = endpoint.apply(request).getData();

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getReleases()).singleElement().satisfies(release -> {
            assertThat(release.getReleaseName()).isEqualTo(RELEASE);
            assertThat(release.getStatus()).isEqualTo("SUCCESS");
        });
        verify(authorization, times(4)).checkCurrent(true);
        verify(helm).uninstall(anyString(), eq(RELEASE), eq(NS));
        verifyNoMoreInteractions(helm);
        assertThat(api.written("DELETE", HPA)).isNull();
    }

    /** 先列出无关命名空间，避免只查第一个 HPA、第一条指标或 kube-system。 */
    @ParameterizedTest
    @ValueSource(strings = {"default", "omitted", "Resource", "ContainerResource", "mixed", "missing",
            "FutureMetric", "emptyMetric", "blankMetric", "duplicate"})
    void blocksResourceDefaultOrIndeterminateMetricsAcrossNamespaces(String type) {
        Map<String, Object> dependent = switch (type) {
            case "default" -> hpa("tenant-b");
            case "omitted" -> Map.of("metadata", Map.of("name", "scaler", "namespace", "tenant-b"), "spec", Map.of());
            default -> hpa("tenant-b", "External", type);
        };
        hpas(api, List.of(hpa("tenant-a", "Pods"), dependent));
        blocked("HPA");
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "foreignHistory", "pending-upgrade", "uninstalling", "superseded",
            "unknown", "uninstalled", "duplicate", "badSecret", "noMetadata", "deleting"})
    void requiresCompletePlatformOwnedHelmHistory(String scenario) {
        List<?> secrets = switch (scenario) {
            case "absent" -> List.of();
            case "foreignHistory" -> List.of(secret(2, "deployed", "c1"), secret(1, "superseded", "c2"));
            case "duplicate" -> List.of(secret(1, "deployed", "c1"), secret(1, "failed", "c1"));
            case "badSecret" -> List.of(Map.of("type", "Opaque",
                    "metadata", secret(1, "deployed", "c1").get("metadata")));
            case "noMetadata" -> List.of(Map.of("type", "helm.sh/release.v1"));
            case "deleting" -> List.of(withMetadata(secret(1, "deployed", "c1"),
                    "deletionTimestamp", "2026-09-01T01:00:00Z"));
            default -> List.of(secret(2, scenario, "c1"), secret(1, "deployed", "c1"));
        };
        history(api, secrets);
        blocked("metrics-server");
    }

    @ParameterizedTest
    @ValueSource(strings = {"deployment", "service", "api", "role", "account", "binding", "missing", "version"})
    void neverDeletesExternallyOwnedOrUnverifiableResources(String kind) {
        switch (kind) {
            case "deployment" -> api.get(DEPLOYMENT, resource("apps/v1", "Deployment", NAME, NS, "other", "1"));
            case "service" -> api.get(SERVICE, resource("v1", "Service", NAME, NS, "other", "1"));
            case "api" -> {
                Map<String, Object> external = apiService("metrics.k8s.io", "v1beta1", NAME, NS, 443);
                external.put("metadata", resource("apiregistration.k8s.io/v1", "APIService",
                        API_NAME, null, "other", "1").get("metadata"));
                api.get(API, external);
            }
            case "role" -> api.absent(RBAC + "clusterroles/system:metrics-server-aggregated-reader");
            case "account" -> api.absent(CORE + "serviceaccounts/metrics-server");
            case "binding" -> api.forbid(RBAC + "clusterrolebindings/metrics-server:system:auth-delegator");
            case "missing" -> api.absent(DEPLOYMENT);
            case "version" -> api.get(SERVICE, resource("v1", "Service", NAME, NS, RELEASE, ""));
            default -> throw new AssertionError(kind);
        }
        blocked("");
    }

    @ParameterizedTest
    @CsvSource({"other,v1beta1,metrics-server,kube-system,443", "metrics.k8s.io,v1,metrics-server,kube-system,443",
            "metrics.k8s.io,v1beta1,other,kube-system,443", "metrics.k8s.io,v1beta1,metrics-server,other,443",
            "metrics.k8s.io,v1beta1,metrics-server,kube-system,8443"})
    void requiresTheActualMetricsServiceBackend(String group, String version, String name, String ns, int port) {
        api.get(API, apiService(group, version, name, ns, port));
        blocked("APIService");
    }

    /** 归属注解可能仍在，但 Service 选择器或实际 Pod 已被改作其他用途。 */
    @ParameterizedTest
    @ValueSource(strings = {"selector", "labels", "account", "port"})
    void blocksRedirectedMetricsBackendWithUnchangedHelmAnnotations(String scenario) {
        Map<String, Object> deployment = resource("apps/v1", "Deployment", NAME, NS, RELEASE, "1");
        Map<String, Object> service = resource("v1", "Service", NAME, NS, RELEASE, "1");
        Map<String, String> other = Map.of("app.kubernetes.io/name", NAME, "app.kubernetes.io/instance", "outside");
        deployment.put("spec", Map.of("template", Map.of(
                "metadata", Map.of("labels", "labels".equals(scenario) ? other : SELECTOR),
                "spec", Map.of("serviceAccountName", "account".equals(scenario) ? "other" : NAME))));
        service.put("spec", Map.of("selector", "selector".equals(scenario) ? other : SELECTOR,
                "ports", List.of(Map.of("port", "port".equals(scenario) ? 8443 : 443))));
        api.get(DEPLOYMENT, deployment);
        api.get(SERVICE, service);
        blocked("metrics-server");
    }

    /** Fabric8 的列表模型会给缺失的 items 补空集合，不能据此推断没有 HPA。 */
    @ParameterizedTest
    @ValueSource(strings = {"emptyObject", "noItems", "wrongList", "wrongApi", "remaining", "wrongItems", "shard",
            "badMetadata", "badToken", "badCount", "badShard"})
    void rejectsMalformedHpaListBeforeDefaultValuesCanHideMissingFields(String scenario) {
        Map<String, Object> page = new LinkedHashMap<>(Map.of("apiVersion", "autoscaling/v2",
                "kind", "HorizontalPodAutoscalerList", "items", List.of()));
        switch (scenario) {
            case "emptyObject" -> page.clear();
            case "noItems" -> page.remove("items");
            case "wrongList" -> page.put("kind", "PodList");
            case "wrongApi" -> page.put("apiVersion", "autoscaling/v1");
            case "remaining" -> page.put("metadata", Map.of("remainingItemCount", 1));
            case "wrongItems" -> page.put("items", Map.of());
            case "badMetadata" -> page.put("metadata", "invalid");
            case "badToken" -> page.put("metadata", Map.of("continue", Map.of()));
            case "badCount" -> page.put("metadata", Map.of("remainingItemCount", "unknown"));
            case "badShard" -> page.put("metadata", Map.of("shardInfo", "unknown"));
            case "shard" -> page.put("metadata", Map.of("shardInfo", Map.of("selector", "private-fragment")));
            default -> throw new AssertionError(scenario);
        }
        api.get(HPA, page);
        blocked("HPA");
    }

    @ParameterizedTest
    @ValueSource(strings = {"hpaForbidden", "hpaAbsent", "hpaNextPage", "noSpec",
            "secretNextPage", "secretRemaining", "secretForbidden"})
    void incompleteOrUnavailableListsAreNeverTreatedAsEmpty(String scenario) {
        switch (scenario) {
            case "hpaForbidden" -> api.forbid(HPA);
            case "hpaAbsent" -> api.absent(HPA);
            case "hpaNextPage" -> api.get(HPA, Map.of("apiVersion", "autoscaling/v2",
                    "kind", "HorizontalPodAutoscalerList",
                    "metadata", Map.of("continue", "private-token"), "items", List.of()));
            case "noSpec" -> hpas(api, List.of(Map.of("metadata", Map.of("name", "private-hpa"))));
            case "secretNextPage" -> api.get(SECRETS, Map.of("kind", "SecretList", "apiVersion", "v1",
                    "metadata", Map.of("continue", "private-token"), "items", List.of(secret(1, "deployed", "c1"))));
            case "secretRemaining" -> api.get(SECRETS, Map.of("kind", "SecretList", "apiVersion", "v1",
                    "metadata", Map.of("remainingItemCount", 1), "items", List.of(secret(1, "deployed", "c1"))));
            case "secretForbidden" -> api.forbid(SECRETS);
            default -> throw new AssertionError(scenario);
        }
        blocked("");
    }

    /** 确认到排队执行期间，以及执行面完成批次检查到真正调用 Helm 之间，都要复核依赖和归属。 */
    @ParameterizedTest
    @CsvSource({"hpa,false", "hpa,true", "deployment,false", "deployment,true", "history,false", "history,true",
            "service,false", "api,false", "rbac,false", "permission,true", "recreated,false", "recreated,true"})
    void changesAfterConfirmationAlwaysStopBeforeHelm(String change, boolean late) {
        confirm();
        if (late) {
            // 预检已完成，进入执行后第一次检查在批次读取前，第二次在批次读取后。
            doNothing().doAnswer(invocation -> {
                changeResource(change);
                return null;
            }).when(authorization).checkCurrent(true);
        } else {
            changeResource(change);
        }

        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getReleases().getFirst().getStatus()).isIn("SKIPPED", "FAILED");
        assertThat(result.getMessage()).isNotBlank();
        verifyNoInteractions(helm);
    }

    private void changeResource(String change) {
        switch (change) {
            case "hpa" -> hpas(api, List.of(hpa("tenant-b", "Resource")));
            case "deployment" -> api.get(DEPLOYMENT, resource("apps/v1", "Deployment", NAME, NS, RELEASE, "2"));
            case "service" -> api.get(SERVICE, resource("v1", "Service", NAME, NS, RELEASE, "2"));
            case "history" -> history(api, List.of(secret(3, "deployed", "c1")));
            case "recreated" -> api.get(SERVICE, withMetadata(resource("v1", "Service", NAME, NS, RELEASE, "1"),
                    "uid", "replacement"));
            case "api" -> api.get(API, apiService("metrics.k8s.io", "v1beta1", "other", NS, 443));
            case "rbac" -> api.absent(RBAC + "namespaces/kube-system/rolebindings/metrics-server-auth-reader");
            case "permission" -> throw new ComponentAuthorization.Denied("管理员权限已撤销");
            default -> throw new AssertionError(change);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"release", "namespace", "version", "extra", "manifest"})
    void cannotRedirectOrExpandUninstall(String scenario) {
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        switch (scenario) {
            case "release" -> spec.setReleaseName("outside");
            case "namespace" -> spec.setNamespace("outside");
            case "version" -> spec.setChartVersion("other");
            case "extra" -> request.setReleases(List.of(spec, spec));
            case "manifest" -> spec.setApplyMode("MANIFEST");
            default -> throw new AssertionError(scenario);
        }
        assertThatThrownBy(() -> endpoint.uninstallPreflight(request)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("固定发布");
        assertThatThrownBy(() -> endpoint.apply(request)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("固定发布");
        verifyNoInteractions(helm, authorization);
    }

    /** 已明确失败的安装可以预检，不确定的 Helm 结果不得自动重试或报告成功。 */
    @Test
    void failedInstallCanBeInspectedAndUnknownRemovalIsNeverRetried() {
        history(api, List.of(secret(1, "failed", "c1")));
        confirm();
        when(helm.uninstall(anyString(), eq(RELEASE), eq(NS))).thenThrow(new IllegalStateException("private-detail"));

        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("未知").doesNotContain("private-");
        assertThat(result.getReleases().getFirst().getStatus()).isEqualTo("UNKNOWN");
        verify(helm).uninstall(anyString(), eq(RELEASE), eq(NS));
        verifyNoMoreInteractions(helm);
    }
}

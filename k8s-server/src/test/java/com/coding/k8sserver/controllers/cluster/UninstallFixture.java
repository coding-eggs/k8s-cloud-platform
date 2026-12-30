package com.coding.k8sserver.controllers.cluster;

import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.kube.ManifestApplier;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.controller;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 本地 API 分别保存 Helm 修订清单和线上对象，用于复现两者的保留策略或归属不一致。 */
final class UninstallFixture implements AutoCloseable {
    static final String CRD = "apiextensions.k8s.io/v1";
    static final String ADMISSION = "admissionregistration.k8s.io/v1";
    static final String APPS = "apps/v1";
    static final String KEEP = "helm.sh/resource-policy";
    static final String CRDS = "/apis/apiextensions.k8s.io/v1/customresourcedefinitions";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    final K8sCluster cluster = new K8sCluster();
    final HelmRunner helm = mock(HelmRunner.class);
    final ComponentAuthorization auth = mock(ComponentAuthorization.class);
    final KubernetesApiFixture api;
    final ComponentInstallController endpoint;
    final ComponentInstallRequestDTO request = new ComponentInstallRequestDTO();
    final ComponentUninstallTarget target;
    final List<Map<String, Object>> manifest = new ArrayList<>();
    final List<Map<String, Object>> definitions = new ArrayList<>();
    final Map<String, Object> release = new LinkedHashMap<>();
    final Map<String, String> labels = new LinkedHashMap<>();

    UninstallFixture(String code, ComponentUninstallTarget target, String chartName) throws IOException {
        this.target = target;
        api = new KubernetesApiFixture();
        // 业务集群专用的发布还要由执行面重读数据库画像，不能信任请求中的字段。
        cluster.setClusterId("c1");
        cluster.setConnectionRevision(1L);
        cluster.setEnabled(1);
        cluster.setClusterRole("BUSINESS");
        K8sClusterMapper store = mock();
        when(store.selectConnectionState("c1")).thenReturn(cluster);
        KubernetesClientFactory factory = spy(new KubernetesClientFactory());
        ReflectionTestUtils.setField(factory, "k8sClusterMapper", store);
        doReturn(api.client).when(factory).getAdminClient("c1");
        doReturn("apiVersion: v1\nkind: Config\n").when(factory).adminKubeconfig("c1");
        endpoint = controller(helm, mock(ManifestApplier.class), auth, factory);
        request.setAction("UNINSTALL");
        request.setComponentCode(code);
        request.setClusterId("c1");
        request.setReleases(List.of(target.spec(Map.of())));
        labels.putAll(Map.of("owner", "helm", "name", target.releaseName(), "version", "2", "status", "deployed",
                "platform.coding/managed", "true", "platform.coding/component", code, "platform.coding/cluster", "c1"));
        release.putAll(Map.of("name", target.releaseName(), "namespace", target.namespace(), "version", 2,
                "info", Map.of("status", "deployed"), "chart", Map.of("metadata", Map.of(
                        "name", chartName, "version", target.chartVersion()))));
        list(CRD, "CustomResourceDefinition", "customresourcedefinitions", definitions);
    }

    @Override
    public void close() {
        api.close();
    }

    /** 模拟 Helm 先压缩并编码 release，再由 Kubernetes 编码 Secret.data 的两层格式。 */
    void publish() {
        String docs = manifest.stream().map(JSON::writeValueAsString).collect(Collectors.joining("\n---\n"));
        release.put("manifest", "---\n" + docs + "\n");
        save(doublyEncoded(release));
    }

    private static String doublyEncoded(Map<String, Object> source) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(JSON.writeValueAsBytes(source));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return Base64.getEncoder().encodeToString(Base64.getEncoder().encode(bytes.toByteArray()));
    }

    void save(String data) {
        Map<String, Object> secret = Map.of("kind", "Secret", "apiVersion", "v1", "type", "helm.sh/release.v1",
                "metadata", Map.of("name", "sh.helm.release.v1." + target.releaseName() + ".v2",
                        "namespace", target.namespace(), "uid", "helm-2", "resourceVersion", "2", "labels", labels),
                "data", Map.of("release", data));
        api.get("/api/v1/namespaces/" + target.namespace() + "/secrets", Map.of(
                "kind", "SecretList", "apiVersion", "v1", "items", List.of(secret)));
    }

    static String path(String version, String plural) {
        return ("v1".equals(version) ? "/api/" : "/apis/") + version + "/" + plural;
    }

    void list(String version, String kind, String plural, List<?> items) {
        api.get(path(version, plural), Map.of("kind", kind + "List", "apiVersion", version, "items", items));
    }

    static Map<String, Object> object(String version, String kind, String ns, String name, Map<String, ?> fields) {
        Map<String, Object> metadata = new LinkedHashMap<>(Map.of("name", name, "uid", kind + "-" + name,
                "resourceVersion", "1"));
        if (ns != null) {
            metadata.put("namespace", ns);
        }
        Map<String, Object> value = new LinkedHashMap<>(Map.of(
                "apiVersion", version, "kind", kind, "metadata", metadata));
        value.putAll(fields);
        return value;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> metadata(Map<String, Object> object) {
        return (Map<String, Object>) object.get("metadata");
    }

    /** 仅线上对象有 Helm 跟踪标签，不能根据这些标签推断该对象出现在已保存的发布清单中。 */
    Map<String, Object> owned(String version, String kind, String plural, String ns, String name,
                              Map<String, ?> fields) {
        Map<String, Object> declared = object(version, kind, ns, name, fields);
        Map<String, Object> live = object(version, kind, ns, name, fields);
        Map<String, Object> annotations = new LinkedHashMap<>(Map.of("meta.helm.sh/release-name", target.releaseName(),
                "meta.helm.sh/release-namespace", target.namespace()));
        if ("CustomResourceDefinition".equals(kind)) {
            metadata(declared).put("annotations", Map.of(KEEP, "keep"));
            annotations.put(KEEP, "keep");
        }
        manifest.add(declared);
        metadata(live).put("annotations", annotations);
        metadata(live).put("labels", Map.of("app.kubernetes.io/managed-by", "Helm"));
        String prefix = ns == null ? "" : "namespaces/" + ns + "/";
        api.get(path(version, prefix + plural + "/" + name), live);
        return live;
    }

    /** 可选 API 只有在 CRD 确实不存在时才能跳过。指定定义就同时提供该版本的完整空列表。 */
    void definition(String group, String version, String kind, String plural, boolean namespaced, boolean managed) {
        String name = plural + "." + group;
        Map<String, Object> spec = Map.of("group", group, "scope", namespaced ? "Namespaced" : "Cluster",
                "names", Map.of("plural", plural, "kind", kind, "listKind", kind + "List"),
                "versions", List.of(Map.of("name", version, "served", true, "storage", true)));
        Map<String, Object> crd = managed
                ? owned(CRD, "CustomResourceDefinition", "customresourcedefinitions", null, name, Map.of("spec", spec))
                : object(CRD, "CustomResourceDefinition", null, name, Map.of("spec", spec));
        definitions.add(crd);
        list(CRD, "CustomResourceDefinition", "customresourcedefinitions", definitions);
        list(group + "/" + version, kind, plural, List.of());
    }

    /** 覆盖暂停、缩容和定时模板，避免测试依赖正在运行的 Pod。 */
    void noWorkloads() {
        list("v1", "Pod", "pods", List.of());
        list("v1", "PodTemplate", "podtemplates", List.of());
        list("v1", "ReplicationController", "replicationcontrollers", List.of());
        list(APPS, "Deployment", "deployments", List.of());
        list(APPS, "DaemonSet", "daemonsets", List.of());
        list(APPS, "ReplicaSet", "replicasets", List.of());
        list(APPS, "StatefulSet", "statefulsets", List.of());
        list("batch/v1", "Job", "jobs", List.of());
        list("batch/v1", "CronJob", "cronjobs", List.of());
    }

    void workload(String version, String kind, String plural, Map<String, ?> template) {
        Map<String, ?> fields = switch (kind) {
            case "Pod" -> template;
            case "PodTemplate" -> Map.of("template", template);
            case "CronJob" -> Map.of("spec", Map.of("suspend", true,
                    "jobTemplate", Map.of("spec", Map.of("template", template))));
            default -> Map.of("spec", Map.of("replicas", 0, "template", template));
        };
        list(version, kind, plural, List.of(object(version, kind, "tenant-b", "consumer", fields)));
    }

    /** 与 API Server 一样，删除后在单对象读取和集群列表中同时反映资源消失。 */
    void deletion(String version, String kind, String plural, List<Map<String, Object>> items,
                  Map<String, Object> item) {
        String path = path(version, "namespaces/" + metadata(item).get("namespace") + "/" + plural + "/"
                + metadata(item).get("name"));
        api.write("DELETE", path, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
        api.afterWrite("DELETE", path, () -> {
            api.absent(path);
            items.remove(item);
            list(version, kind, plural, items);
        });
    }

    void confirm() {
        ComponentUninstallCheck check = endpoint.uninstallPreflight(request).getData();
        assertThat(check.blockReason()).isNull();
        assertThat(check.revision()).matches("[0-9a-f]{64}");
        verifyNoInteractions(helm);
        request.getReleases().getFirst().setValues(Map.of("confirmRelease", target.releaseName(),
                "uninstallRevision", check.revision()));
    }

    void blocked(String reason) {
        ComponentUninstallCheck check = endpoint.uninstallPreflight(request).getData();
        assertThat(check.blockReason()).isNotBlank().contains(reason).doesNotContain("private-", "127.0.0.1", "https://");
        assertThat(check.revision()).isNull();
        verifyNoInteractions(helm);
    }

    /** 两阶段发布只卸载一次，目标名和作用域不能由请求任意指定。 */
    void removesOnce() {
        confirm();
        when(helm.uninstall(anyString(), eq(target.releaseName()), eq(target.namespace())))
                .thenReturn(new HelmResult(true, 0, "removed"));
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.getMessage()).isNull();
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getReleases()).singleElement().satisfies(row -> {
            assertThat(row.getReleaseName()).isEqualTo(target.releaseName());
            assertThat(row.getStatus()).isEqualTo("SUCCESS");
        });
        verify(helm).uninstall(anyString(), eq(target.releaseName()), eq(target.namespace()));
        verifyNoMoreInteractions(helm);
    }

    /** 第二次鉴权处于整批校验与最终写前复核之间。 */
    void changesBeforeHelm(Runnable change) {
        confirm();
        doNothing().doAnswer(call -> {
            change.run();
            return null;
        }).when(auth).checkCurrent(true);
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getReleases().getFirst().getStatus()).isIn("SKIPPED", "FAILED");
        verifyNoInteractions(helm);
    }
}

package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ImageListItemDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ChartImageCatalogService;
import com.coding.k8sserver.components.ChartImageOverlay;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeList;
import io.fabric8.kubernetes.api.model.PersistentVolumeBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.AdditionalAnswers;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证存储组件生命周期中的磁盘与副本校验。 */
class LonghornLifecycleTest {
    static final LonghornPlan PLAN = new LonghornPlan(List.of("n1", "n2"), "/mnt/longhorn", 2, 10);

    @Test
    void validateDiskAndReplicas() {
        for (String path : List.of("/", "/var/lib/kubelet", "/mnt/../etc", "/mnt/foo;id", "/data", "/mnt/foo bar")) {
            assertThatThrownBy(() -> new LonghornPlan(PLAN.nodes(), path, 2, 10).validate()).hasMessageContaining("挂载点");
        }
        assertThatThrownBy(() -> new LonghornPlan(PLAN.nodes(), PLAN.diskPath(), 3, 10).validate()).hasMessageContaining("副本");
        assertThatThrownBy(() -> new LonghornPlan(List.of("a","a"), PLAN.diskPath(), 2, 10).validate()).hasMessageContaining("节点");
        new LonghornPlan(List.of("n2", "n1", "n3"), PLAN.diskPath(), 2, 10).requireCompatible(PLAN);
    }

    @Test
    void probeIsReadOnlyAndBounded() {
        PodSpec spec = LonghornPreflight.pod("n1", PLAN.diskPath(), LonghornPlan.PROBE_IMAGE, false).getSpec();
        assertThat(spec.getAutomountServiceAccountToken()).isFalse();
        assertThat(spec.getActiveDeadlineSeconds()).isEqualTo(60);
        assertThat(spec.getVolumes()).allMatch(v -> "Directory".equals(v.getHostPath().getType()));
        Container c = spec.getContainers().getFirst();
        assertThat(c.getVolumeMounts()).allMatch(v -> Boolean.TRUE.equals(v.getReadOnly()));
        assertThat(c.getSecurityContext().getPrivileged()).isFalse();
        assertThat(c.getCommand()).contains(PLAN.diskPath(), "new");
        Node n = new NodeBuilder().withNewStatus().withNewNodeInfo().withOperatingSystem("linux")
                .withArchitecture("amd64").withKernelVersion("6.18-microsoft-standard-WSL2").endNodeInfo().endStatus().build();
        assertThat(LonghornPreflight.blocked(n)).contains("WSL");
    }

    /** 并发预检按计划顺序返回结果，单个节点拒绝访问不应中断其他节点，也不能创建探测 Pod。 */
    @Test
    void reportsBlockedAndInaccessibleNodesInPlanOrder() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.forbid("/api/v1/nodes/n1");
            api.absent("/api/v1/nodes/n2");

            // 第二个节点先返回，报告仍应先列出计划中的第一个节点。
            KubernetesClient client = delayFirstNodeUntilSecondRead(api.client);
            LonghornPlan.Report report = LonghornPreflight.inspect(client, PLAN, null, null, false);

            assertThat(report.results()).extracting(LonghornPlan.Result::node).containsExactly("n1", "n2");
            assertThat(report.results()).noneMatch(LonghornPlan.Result::passed);
            assertThat(report.results().getFirst().message()).contains("无法完成预检");
            assertThat(report.results().getLast().message()).contains("节点不存在");
            assertThat(api.posted("/api/v1/namespaces/kube-system/pods")).isNull();
        }
    }

    /** 只控制两个节点的读取顺序，仍通过本地 API 返回真实的 403 和 404。串行执行会触发等待超时。 */
    private static KubernetesClient delayFirstNodeUntilSecondRead(KubernetesClient api) {
        KubernetesClient client = mock(KubernetesClient.class, AdditionalAnswers.delegatesTo(api));
        NonNamespaceOperation<Node, NodeList, Resource<Node>> nodes = mock();
        Resource<Node> first = mock();
        Resource<Node> second = mock();
        when(client.nodes()).thenReturn(nodes);
        when(nodes.withName("n1")).thenReturn(first);
        when(nodes.withName("n2")).thenReturn(second);
        CountDownLatch secondRead = new CountDownLatch(1);
        when(first.get()).thenAnswer(call -> {
            // 断言超时直接暴露并发退化，不能被生产代码当成普通节点访问失败。
            assertThat(secondRead.await(5, TimeUnit.SECONDS)).as("两个节点应并行预检").isTrue();
            return api.nodes().withName("n1").get();
        });
        when(second.get()).thenAnswer(call -> {
            Node node = api.nodes().withName("n2").get();
            secondRead.countDown();
            return node;
        });
        return client;
    }

    /** 同名 Pod 被替换时不能接受新 Pod 的成功状态。镜像、超时和脚本失败均需清理探测 Pod。 */
    @ParameterizedTest
    @CsvSource({"replacement,Succeeded,预检 Pod 已被移除", "original,Pending,无法拉取预检镜像",
            "original,DeadlineExceeded,预检超时", "original,Failed,磁盘脚本失败"})
    void probeFailuresKeepTheirReasonAndDeleteTheOriginalPod(String uid, String state, String reason) throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get("/api/v1/nodes/n1", readyNode());
            String pods = "/api/v1/namespaces/kube-system/pods";
            String path = pods + "/probe";
            Map<String, String> identity = Map.of("namespace", "kube-system", "name", "probe", "uid", "original");
            Map<String, Object> created = Map.of("apiVersion", "v1", "kind", "Pod", "metadata", identity);
            api.post(pods, created);
            Map<String, Object> status = switch (state) {
                case "Pending" -> Map.of("phase", state, "containerStatuses", List.of(Map.of(
                        "state", Map.of("waiting", Map.of("reason", "ImagePullBackOff")))));
                case "DeadlineExceeded" -> Map.of("phase", "Failed", "reason", state);
                default -> Map.of("phase", state);
            };
            api.get(path, Map.of("apiVersion", "v1", "kind", "Pod", "status", status,
                    "metadata", Map.of("namespace", "kube-system", "name", "probe", "uid", uid)));
            api.get(path + "/log", "磁盘脚本失败");
            api.write("DELETE", path, 200, created);

            LonghornPlan plan = new LonghornPlan(List.of("n1"), PLAN.diskPath(), 1, 10);
            LonghornPlan.Result result = LonghornPreflight.inspect(api.client, plan, null, null, false)
                    .results().getFirst();

            assertThat(result.passed()).isFalse();
            assertThat(result.message()).contains(reason);
            assertThat(api.written("DELETE", path)).isNotNull();
        }
    }

    private static Node readyNode() {
        return new NodeBuilder().withNewMetadata().withName("n1").endMetadata().withNewSpec().endSpec()
                .withNewStatus().withNewNodeInfo().withOperatingSystem("linux").withArchitecture("amd64").endNodeInfo()
                .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build();
    }

    @Test
    void missingDirectoryUsesCurrentPodEventAndAlwaysDeletesProbe() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get("/api/v1/nodes/n1", readyNode());
            String base = "/api/v1/namespaces/kube-system/";
            Pod pod = new PodBuilder(LonghornPreflight.pod("n1", PLAN.diskPath(), LonghornPlan.PROBE_IMAGE, false))
                    .editMetadata().withUid("current").withName("check").endMetadata()
                    .withNewStatus().withPhase("Pending").endStatus().build();
            api.post(base + "pods", pod);
            api.get(base + "pods/check", pod);
            api.write("DELETE", base + "pods/check", 200, pod);
            Event warning = new EventBuilder().withNewInvolvedObject().withUid("current").endInvolvedObject()
                    .withReason("FailedMount").withMessage("MountVolume.SetUp failed for volume \"disk\" : hostPath type check failed, "
                            + "/mnt/longhorn is not a directory, unable to determine its type: path \"/mnt/longhorn\" does not exist").build();
            assertThat(LonghornPreflight.mountFailure(List.of(warning), "previous", PLAN.diskPath())).isNull();
            api.get(base + "events", Map.of("items", List.of(warning)));
            LonghornPlan plan = new LonghornPlan(List.of("n1"), PLAN.diskPath(), 1, 10);
            LonghornPlan.Result result = LonghornPreflight.inspect(api.client, plan, null, null, false)
                    .results().getFirst();
            assertThat(result.passed()).isFalse();
            assertThat(result.message()).contains("/mnt/longhorn 不存在");
            assertThat(api.written("DELETE", base + "pods/check")).isNotNull();
        }
    }

    @Test
    void onlyExpectedDiskReadyIsSuccess() {
        GenericKubernetesResource n = new GenericKubernetesResource();
        n.setAdditionalProperty("spec", Map.of("disks",Map.of("d",Map.of("path", PLAN.diskPath(), "allowScheduling",true))));
        assertThat(LonghornManagedRelease.ready(n,PLAN.diskPath())).isFalse();
        n.setAdditionalProperty("status", Map.of("diskStatus",Map.of("d",Map.of("conditions", List.of(Map.of("type","Ready","status","True"))))));
        assertThat(LonghornManagedRelease.ready(n,PLAN.diskPath())).isTrue();
        assertThat(LonghornManagedRelease.ready(n,"/mnt/other")).isFalse();
    }

    @Test
    void releaseAndDriverAreProtectedBeforeCallingHelm() throws Exception {
        ReleaseInstallSpecDTO spec = new ReleaseInstallSpecDTO();
        spec.setChartCode("longhorn");
        spec.setChartVersion(LonghornPlan.VERSION);
        spec.setNamespace(LonghornPlan.NS);
        spec.setReleaseName(LonghornPlan.RELEASE);
        spec.setValues(Map.of("confirmRelease", LonghornPlan.RELEASE));
        ComponentInstallRequestDTO req = new ComponentInstallRequestDTO();
        req.setClusterId("c1");
        req.setAction("UNINSTALL");
        req.setComponentCode("other");
        req.setReleases(List.of(spec));
        assertThatThrownBy(() -> LonghornLifecycle.matches(req)).hasMessageContaining("固定");
        req.setComponentCode("longhorn");
        assertThat(LonghornLifecycle.matches(req)).isTrue();
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
            when(factory.getAdminClient("c1")).thenReturn(api.client);
            LonghornLifecycle entry = new LonghornLifecycle(factory);
            String secrets = "/api/v1/namespaces/longhorn-system/secrets";
            api.get(secrets, Map.of("items", List.of(Map.of("metadata",Map.of("name","foreign")))));
            assertThatThrownBy(() -> entry.openUninstall(req, LonghornPlan.UNINSTALL_TARGET)).hasMessageContaining("不能接管");
            api.get(secrets, Map.of("items",List.of(Map.of("type", "helm.sh/release.v1", "metadata",Map.of(
                    "namespace", LonghornPlan.NS, "name", "sh.helm.release.v1.platform-longhorn.v1",
                    "uid", "release-uid", "resourceVersion", "9",
                    "labels",Map.of("name", LonghornPlan.RELEASE, "owner", "helm", "status", "deployed",
                    "platform.coding/cluster","c1","platform.coding/component","longhorn","platform.coding/managed","true"))))));
            Map<String, List<Object>> empty = Map.of("items", List.of());
            api.get("/apis/storage.k8s.io/v1/storageclasses",empty);
            api.get("/api/v1/persistentvolumeclaims", Map.of("items",List.of(
                    new PersistentVolumeClaimBuilder().withNewMetadata().withNamespace("app").withName("cache").endMetadata()
                            .withNewSpec().withStorageClassName("longhorn").endSpec().build())));
            // 同一单例处理重复请求时重新核对集群归属，每次成功检查都产生独立的发布对象。
            ComponentLifecycle.ManagedUninstall lifecycle = entry.openUninstall(req, LonghornPlan.UNINSTALL_TARGET);
            assertThat(lifecycle).isInstanceOf(LonghornManagedRelease.class);
            assertThat(entry.openUninstall(req, LonghornPlan.UNINSTALL_TARGET)).isNotSameAs(lifecycle);
            AtomicBoolean ran = new AtomicBoolean();
            assertThatThrownBy(() -> lifecycle.uninstall(() -> {ran.set(true); return null;})).hasMessageContaining("app/cache");
            assertThat(ran.get()).isFalse();
            api.get("/api/v1/persistentvolumeclaims",empty);
            api.get("/api/v1/persistentvolumes", Map.of("items",List.of(
                    new PersistentVolumeBuilder().withNewMetadata().withName("retained").endMetadata()
                            .withNewSpec().withNewCsi().withDriver("driver.longhorn.io").endCsi().endSpec().build())));
            assertThatThrownBy(() -> lifecycle.uninstall(() -> null)).hasMessageContaining("retained");
            api.get("/api/v1/persistentvolumes",empty);
            api.get("/apis/storage.k8s.io/v1/volumeattachments",empty);
            String base = "/apis/longhorn.io/v1beta2/";
            for (String plural : List.of("volumes", "replicas", "volumeattachments", "snapshots", "backups",
                    "backupvolumes", "backingimages", "backupbackingimages", "systembackups", "systemrestores",
                    "orphans", "engines", "sharemanagers", "backingimagedatasources")) {
                api.get(base + plural, empty);
            }
            String setting = base + "namespaces/longhorn-system/settings/deleting-confirmation-flag";
            Map<String, Object> flag = deletionSetting("false", "7");
            Map<String, Object> opened = deletionSetting("true", "8");
            api.get(setting, flag);
            api.write("PUT", setting, 200, opened);
            api.afterWrite("PUT", setting, () -> api.get(setting, opened));
            api.get("/api/v1/nodes",empty);
            api.get(base+"backups", Map.of("items",List.of(Map.of("metadata",Map.of("name","backup-one")))));
            assertThatThrownBy(() -> lifecycle.uninstall(() -> null)).hasMessageContaining("backup-one");
            assertThat(api.written("PUT",setting)).isNull();
            api.get(base+"backups",empty);
            assertThat(lifecycle.revision()).isNotBlank();
            assertThat(lifecycle.uninstall(() -> {
                // 模拟回退已落地，同一设置的版本由服务端更新。
                api.write("PUT", setting, 200, deletionSetting("false", "9"));
                return new HelmResult(false,1,"hook failure");
            }).ok()).isFalse();
            assertThat(api.written("PUT",setting)).contains("\"value\":\"false\"");
            api.get(setting, flag);
            api.write("PUT", setting, 200, opened);
            assertThat(lifecycle.uninstall(() -> new HelmResult(true,0,"ok")).ok()).isTrue();
            assertThat(api.written("PUT",setting)).contains("\"value\":\"true\"");
        }
    }

    private static Map<String, Object> deletionSetting(String value, String version) {
        return Map.of("apiVersion", "longhorn.io/v1beta2", "kind", "Setting", "value", value,
                "metadata", Map.of("name", "deleting-confirmation-flag", "namespace", LonghornPlan.NS,
                        "uid", "flag", "resourceVersion", version));
    }

    @Test
    void catalogIncludesRuntimeAndProbeAndOverlayPreservesScheduling() throws Exception {
        String charts = "src/main/resources/charts";
        List<ImageListItemDTO> images = new ChartImageCatalogService(new ChartBundle(charts)).list("harbor.test", "team").stream()
                .filter(i -> i.getChart().startsWith("components/longhorn/")).toList();
        assertThat(images).hasSize(14).allMatch(i -> i.getMirrored().startsWith("harbor.test/team/docker.io/"));
        Map<String, Object> overlay =
                ChartImageOverlay.of(Path.of(charts,"components","longhorn",LonghornPlan.VERSION,"chart"), "harbor.test","team");
        Map<String, Object> values = ChartImageOverlay.merge(overlay, PLAN.values());
        assertThat(values.get("global")).isEqualTo(Map.of("imageRegistry","harbor.test/team/docker.io",
                "nodeSelector", Map.of(LonghornPlan.LABEL,"true")));
        assertThat(((Map<?,?>)values.get("persistence")).get("defaultClass")).isEqualTo(false);
        assertThat(((Map<?,?>)values.get("persistence")).get("reclaimPolicy")).isEqualTo("Retain");
        String yaml = JsonMapper.builder().build().writeValueAsString(values);
        assertThat(yaml).contains("platform.coding/longhorn:true", "createDefaultDiskLabeledNodes", "/mnt/longhorn");
    }
}

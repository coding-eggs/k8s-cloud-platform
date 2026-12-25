package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ImageListItemDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.components.ChartImageCatalogService;
import com.coding.k8sserver.components.ChartImageOverlay;
import com.coding.k8sserver.helm.ChartBundle;
import io.fabric8.kubernetes.api.model.*;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.helm.HelmResult;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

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

    @Test
    void missingDirectoryUsesCurrentPodEventAndAlwaysDeletesProbe() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            Node node = new NodeBuilder().withNewMetadata().withName("n1").endMetadata().withNewSpec().endSpec().withNewStatus().withNewNodeInfo()
                    .withOperatingSystem("linux").withArchitecture("amd64").endNodeInfo()
                    .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build();
            api.get("/api/v1/nodes/n1", node);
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
            LonghornPlan.Result result = LonghornPreflight.inspect(api.client, plan, null, null).results().getFirst();
            assertThat(result.passed()).isFalse();
            assertThat(result.message()).contains("/mnt/longhorn 不存在");
            assertThat(api.written("DELETE", base + "pods/check")).isNotNull();
        }
    }

    @Test
    void onlyExpectedDiskReadyIsSuccess() {
        GenericKubernetesResource n = new GenericKubernetesResource();
        n.setAdditionalProperty("spec", Map.of("disks",Map.of("d",Map.of("path", PLAN.diskPath(), "allowScheduling",true))));
        assertThat(LonghornLifecycle.ready(n,PLAN.diskPath())).isFalse();
        n.setAdditionalProperty("status", Map.of("diskStatus",Map.of("d",Map.of("conditions", List.of(Map.of("type","Ready","status","True"))))));
        assertThat(LonghornLifecycle.ready(n,PLAN.diskPath())).isTrue();
        assertThat(LonghornLifecycle.ready(n,"/mnt/other")).isFalse();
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
            String secrets = "/api/v1/namespaces/longhorn-system/secrets";
            api.get(secrets, Map.of("items", List.of(Map.of("metadata",Map.of("name","foreign")))));
            assertThatThrownBy(() -> new LonghornLifecycle(api.client, req)).hasMessageContaining("不能接管");
            api.get(secrets, Map.of("items",List.of(Map.of("metadata",Map.of("labels",Map.of(
                    "platform.coding/cluster","c1","platform.coding/component","longhorn","platform.coding/managed","true"))))));
            Map<String, List<Object>> empty = Map.of("items", List.of());
            api.get("/apis/storage.k8s.io/v1/storageclasses",empty);
            api.get("/api/v1/persistentvolumeclaims", Map.of("items",List.of(
                    new PersistentVolumeClaimBuilder().withNewMetadata().withNamespace("app").withName("cache").endMetadata()
                            .withNewSpec().withStorageClassName("longhorn").endSpec().build())));
            LonghornLifecycle lifecycle = new LonghornLifecycle(api.client, req);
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
                    "backupvolumes", "backingimages", "backupbackingimages", "systembackups", "systemrestores", "orphans")) {
                api.get(base + plural, empty);
            }
            String setting = base + "namespaces/longhorn-system/settings/deleting-confirmation-flag";
            Map<String, Object> flag = Map.of("apiVersion","longhorn.io/v1beta2","kind","Setting","value","false",
                    "metadata",Map.of("name","deleting-confirmation-flag","namespace","longhorn-system","resourceVersion","7"));
            api.get(setting,flag);
            api.write("PUT",setting,200,flag);
            api.get("/api/v1/nodes",empty);
            api.get(base+"backups", Map.of("items",List.of(Map.of("metadata",Map.of("name","backup-one")))));
            assertThatThrownBy(() -> lifecycle.uninstall(() -> null)).hasMessageContaining("backup-one");
            assertThat(api.written("PUT",setting)).isNull();
            api.get(base+"backups",empty);
            assertThat(lifecycle.uninstall(() -> {
                api.get(setting, Map.of("apiVersion","longhorn.io/v1beta2","kind","Setting","value","true",
                        "metadata",Map.of("name","deleting-confirmation-flag","namespace","longhorn-system","resourceVersion","8")));
                return new HelmResult(false,1,"hook failure");
            }).ok()).isFalse();
            assertThat(api.written("PUT",setting)).contains("\"value\":\"false\"");
            api.get(setting, flag);
            assertThat(lifecycle.uninstall(() -> new HelmResult(true,0,"ok")).ok()).isTrue();
            assertThat(api.written("PUT",setting)).contains("\"value\":\"true\"");
        }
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

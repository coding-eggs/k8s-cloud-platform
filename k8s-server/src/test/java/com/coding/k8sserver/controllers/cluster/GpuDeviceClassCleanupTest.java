package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.GpuDeviceClass.*;
import com.coding.k8score.operations.core.*;
import com.coding.k8sserver.KubernetesApiFixture;
import com.fasterxml.jackson.databind.JsonNode;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/** 验证设备类清理范围和依赖检查。 */
class GpuDeviceClassCleanupTest {
    private static final String BASE = "/apis/resource.k8s.io/v1/";
    private static final String ID = "nvidia-geforce-rtx-5090-d-32gb";
    private static final String KEY = DraInventory.PREFIX + ID;
    private static final String CLASS = BASE + "deviceclasses/" + ID;
    private static final Delete COMMAND = new Delete("c", ID, "uid", "123");
    private static final String QUOTAS = "/api/v1/resourcequotas";
    private static final Map<String,String> META = Map.of("name","train","namespace","movie");

    private GenericKubernetesResource fixture(KubernetesApiFixture api) {
        for (String path : List.of(BASE+"resourceslices", BASE+"resourceclaims", BASE+"resourceclaimtemplates",
                QUOTAS, "/api/v1/pods", "/api/v1/replicationcontrollers", "/api/v1/podtemplates",
                "/apis/apps/v1/deployments", "/apis/apps/v1/replicasets", "/apis/apps/v1/statefulsets",
                "/apis/apps/v1/daemonsets", "/apis/batch/v1/jobs", "/apis/batch/v1/cronjobs")) {
            api.get(path, Map.of("items", List.of()));
        }
        String attrs = "device.attributes['gpu.nvidia.com']";
        String mem = "device.capacity['gpu.nvidia.com'].memory";
        String cel = "device.driver == 'gpu.nvidia.com' && " + attrs + ".type == 'gpu' && "
                + attrs + ".productName == 'NVIDIA GeForce RTX 5090 D' && "
                + mem + ".compareTo(quantity('31Gi')) > 0 && " + mem + ".compareTo(quantity('32Gi')) <= 0";
        GenericKubernetesResource dc = Serialization.unmarshal(Serialization.asJson(Map.of("kind","DeviceClass","apiVersion","resource.k8s.io/v1",
                "metadata", Map.of("name",ID, "uid","uid", "resourceVersion","123",
                        "labels",Map.of("app.kubernetes.io/managed-by","platform-gpu")),
                "spec", Map.of("selectors",List.of(Map.of("cel",Map.of("expression",cel)))))), GenericKubernetesResource.class);
        api.get(CLASS, dc);
        api.write("DELETE", CLASS, 200, Map.of("kind","Status","apiVersion","v1","status","Success"));
        return dc;
    }

    @Test void onlyManagedClassesRemainInCatalogAndDetailWithoutDevices() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GenericKubernetesResource dc = fixture(api);
            api.get(BASE+"deviceclasses", Map.of("items",List.of(dc,Map.of("metadata",Map.of("name","external")))));
            GpuDeviceClass.Inventory history = GpuDeviceClassOperations.inventory(api.client, List.of());
            assertThat(history.classes()).containsOnlyKeys(ID);
            assertThat(history.classes().get(ID)).isEqualTo(new Summary("NO_DEVICES",true,List.of(),
                    "NVIDIA GeForce RTX 5090 D",32L));
            GpuDeviceClass.Detail detail = GpuDeviceClassOperations.detail(api.client,GpuQuotaRules.from(List.of()),ID);
            assertThat(detail.state()).isEqualTo("NO_DEVICES");
            assertThat(detail.actualYaml()).contains(ID);
            assertThat(detail.expectedYaml()).contains(ID);
            api.forbid(BASE+"deviceclasses");
            assertThat(GpuDeviceClassOperations.inventory(api.client, List.of()).classesKnown()).isFalse();
        }
    }

    @Test void activeAndDormantTemplatesClaimsAndZeroQuotasAllBlockDeletion() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            fixture(api);
            Map<String, Map<String, ? extends Object>> pod = Map.of("metadata",META,"spec",Map.of("initContainers",List.of(Map.of("name","test",
                    "resources",Map.of("limits",Map.of(KEY,"1"))))));
            Map<String, Map<String, ? extends Object>> terminal =
                    Map.of("metadata", META, "spec",pod.get("spec"),"status",Map.of("phase","Succeeded"));
            api.get("/api/v1/pods", Map.of("items",List.of(pod, terminal)));
            api.get("/apis/apps/v1/deployments", Map.of("items",List.of(Map.of("metadata",META,
                    "spec",Map.of("replicas",0,"template",pod)))));
            api.get("/apis/batch/v1/cronjobs", Map.of("items",List.of(Map.of("metadata",META,"spec",Map.of(
                    "jobTemplate",Map.of("spec",Map.of("template",pod)))))));
            api.get(QUOTAS, Map.of("items",List.of(Map.of("metadata",META,"spec",Map.of("hard",Map.of("requests."+KEY,"0"))),
                    Map.of("metadata",Map.of("name","other","namespace","demo"),"spec",Map.of("hard",
                            Map.of(ID+".deviceclass.resource.k8s.io/devices","2"))))));
            Map<String, String> direct = Map.of("deviceClassName",ID);
            Map<String, Map<String, List<Map<String, Map<String, String>>>>> spec =
                    Map.of("devices",Map.of("requests",List.of(Map.of("exactly",direct))));
            api.get(BASE+"resourceclaims",Map.of("items",List.of(Map.of("metadata",META,"spec",spec))));
            Map<String, List<Map<String, String>>> alternative = Map.of("firstAvailable", List.of(direct));
            Map<String, Map<String, Map<String, List<Map<String, List<Map<String, String>>>>>>> template =
                    Map.of("spec", Map.of("devices", Map.of("requests",List.of(alternative))));
            api.get(BASE+"resourceclaimtemplates", Map.of("items",List.of(Map.of("metadata",META,"spec",template))));
            GpuDeviceClass.Check result = GpuDeviceClassCleanup.check(api.client, ID);
            assertThat(result.errors()).isEmpty();
            assertThat(result.dependencies()).extracting(Dependency::kind).containsExactlyInAnyOrder(
                    "Pod","Deployment","CronJob","ResourceQuota","ResourceQuota","ResourceClaim","ResourceClaimTemplate");
            assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client, COMMAND)).hasMessageContaining("依赖");
            assertThat(api.written("DELETE", CLASS)).isNull();
        }
    }

    @Test void noDeletionOnUncertainOwnershipOrReadFailure() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GenericKubernetesResource dc = fixture(api);
            api.forbid("/apis/apps/v1/replicasets");
            api.absent(QUOTAS);
            api.get(BASE+"resourceclaims",Map.of("metadata",Map.of("continue","same"),"items",List.of()));
            assertThat(GpuDeviceClassCleanup.check(api.client,ID).errors()).hasSize(3);
            assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client, COMMAND)).hasMessageContaining("依赖");
            dc.getAdditionalProperties().put("spec",Map.of("selectors",List.of()));
            api.get(CLASS,dc);
            assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client, COMMAND)).hasMessageContaining("平台管理");
            api.get(CLASS, Map.of("metadata", Map.of("name",ID)));
            assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client, COMMAND)).hasMessageContaining("平台管理");
            assertThat(api.written("DELETE", CLASS)).isNull();
        }
    }

    @Test void returnedDeviceEvenWithoutANodeRecordBlocksDeleteAfterSuccessfulPreview() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            fixture(api);
            assertThat(GpuDeviceClassCleanup.check(api.client,ID).allowed()).isTrue();
            Map<String, Object> device = Map.of("name","gpu0","attributes",Map.of("gpu.nvidia.com/type",Map.of("string","gpu"),
                    "productName",Map.of("string","NVIDIA GeForce RTX 5090 D")),
                    "capacity",Map.of("memory", Map.of("value","32579Mi")));
            api.get(BASE+"resourceslices",Map.of("items",List.of(Map.of("metadata", Map.of("name","slice-a"),
                    "spec",Map.of("driver","gpu.nvidia.com","nodeName","gone","pool",Map.of("name","p","generation",1,"resourceSliceCount",1),"devices",List.of(device))))));
            assertThat(GpuDeviceClassCleanup.check(api.client, ID).dependencies()).extracting(Dependency::kind)
                    .containsExactly("ResourceSlice");
            assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client, COMMAND)).hasMessageContaining("依赖");
            assertThat(api.written("DELETE", CLASS)).isNull();
        }
    }

    @Test void incompleteSlicePoolOrUnreadableInventoryCannotLookEmpty() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GenericKubernetesResource dc = fixture(api);
            api.get(BASE+"deviceclasses", Map.of("items",List.of(dc)));
            api.get("/api/v1/nodes",Map.of("items",List.of()));
            api.forbid(BASE+"resourceslices");
            assertThat(GpuDeviceClassOperations.detail(api.client, GpuQuotaRules.observe(api.client), ID).state())
                    .isEqualTo("SUPPLY_UNKNOWN");
            api.get(BASE+"resourceslices",Map.of("items",List.of(Map.of("metadata", Map.of("name","half"),
                    "spec",Map.of("driver","gpu.nvidia.com","pool",Map.of("name","p","generation",2,"resourceSliceCount",2))))));
            assertThat(GpuDeviceClassCleanup.check(api.client,ID).errors()).singleElement().asString().contains("尚未上报完整");
            assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client, COMMAND)).hasMessageContaining("依赖");
        }
    }

    @Test void deletionRequiresSameUidAndResourceVersionAndUsesServerPreconditions() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            fixture(api);
            for (GpuDeviceClass.Delete stale : List.of(new Delete("c",ID,"old","123"), new Delete("c",ID,"uid","old"))) {
                assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client,stale)).hasMessageContaining("已变化");
            }
            assertThat(api.written("DELETE", CLASS)).isNull();
            GpuDeviceClassCleanup.delete(api.client,COMMAND);
            JsonNode body = Serialization.jsonMapper().readTree(api.written("DELETE",CLASS));
            assertThat(body.at("/preconditions/uid").asText()).isEqualTo("uid");
            assertThat(body.at("/preconditions/resourceVersion").asText()).isEqualTo("123");
        }
    }

    /** 连续两页返回同一个游标时必须终止扫描并阻止删除。 */
    @Test
    void repeatingPageTokenPreventsDeletion() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            fixture(api);
            api.get(QUOTAS, Map.of("metadata", Map.of("continue", "repeat"), "items", List.of()));
            assertThat(GpuDeviceClassCleanup.check(api.client, ID).errors())
                    .anyMatch(message -> message.contains("返回的数据不完整"));
            assertThatThrownBy(() -> GpuDeviceClassCleanup.delete(api.client, COMMAND));
            assertThat(api.written("DELETE", CLASS)).isNull();
        }
    }
}

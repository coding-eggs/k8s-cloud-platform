package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuDeviceClass;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.core.DraInventory;
import com.coding.k8score.operations.core.GpuDeviceClassOperations;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证设备类操作所需的平台授权。 */
class GpuDeviceClassTest {
    private static final String ID = "nvidia-geforce-rtx-5090-d-32gb";
    private static final String CLASSES = "/apis/resource.k8s.io/v1/deviceclasses";
    private static final String QUOTAS = "/api/v1/resourcequotas";
    private static final String KEY = "requests." + DraInventory.PREFIX + ID;
    private static final GpuDeviceClass.Query QUERY = new GpuDeviceClass.Query("c", ID);

    @Test void onlyAuthorizedPlatformRequestsCanResolveNodesOrAccessTheCluster() {
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
        KubernetesOperationsFactory ops = mock(KubernetesOperationsFactory.class);
        NodeController ctl = new NodeController(ops, access, clients);
        doThrow(new IllegalArgumentException("denied")).when(access).assertClusterAccess("c");
        assertThat(ctl.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> ctl.gpuInventory("c")).hasMessage("denied");
        assertThatThrownBy(() -> ctl.deviceClass(QUERY)).hasMessage("denied");
        assertThatThrownBy(() -> ctl.repairDeviceClass(QUERY)).hasMessage("denied");
        assertThatThrownBy(() -> ctl.checkDeviceClass(QUERY)).hasMessage("denied");
        assertThatThrownBy(() -> ctl.deleteDeviceClass(new GpuDeviceClass.Delete("c", ID, "uid", "1"))).hasMessage("denied");
        verifyNoInteractions(ops, clients);
    }

    @Test void permissionSeedAndMigrationAgree() throws Exception {
        for (String file : List.of("install.sql","migration/V2026_12_19_1__gpu_device_class.sql")) {
            String sql = Files.readString(Path.of("../platform-data/src/main/resources/db",file));
            for (String suffix : List.of("detail","repair")) {
                assertThat(sql).contains("'/nodes/gpu-device-class/" + suffix + "','POST','platform:cluster:manage'",
                        "'builtin_role_admin','perm_gpu_dc_" + suffix + "'");
            }
        }
    }

    @Test void liveRepairOnlyCreatesTheMissingClassAndNeverWritesQuotaOrReplacesConflicts() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
            when(clients.getAdminClient("c")).thenReturn(api.client);
            NodeController ctl =
                    new NodeController(mock(KubernetesOperationsFactory.class),mock(ResourceAccessResolver.class),clients);
            api.get("/api/v1/nodes", new NodeListBuilder().addNewItem().withNewMetadata()
                    .withName("gpu").endMetadata().endItem().build());
            Map<String, Object> spec = Map.of("driver", "gpu.nvidia.com", "nodeName", "gpu",
                    "pool", Map.of("name","gpu","generation",1,"resourceSliceCount",1),
                    "devices",List.of(Map.of("name","card","attributes",Map.of(
                            "productName",Map.of("string","NVIDIA GeForce RTX 5090 D"),"type",Map.of("string","gpu")),
                            "capacity",Map.of("memory",Map.of("value","32579Mi")))));
            api.get("/apis/resource.k8s.io/v1/resourceslices", Map.of("items",
                    List.of(Map.of("metadata", Map.of("name","gpu"),"spec",spec))));
            GpuDeviceClass.Detail missing = ctl.deviceClass(QUERY).getData();
            assertThat(missing.state()).isEqualTo("CLASS_MISSING");
            assertThat(missing.actualYaml()).isNull();
            KubernetesSerialization yaml = new KubernetesSerialization();
            GenericKubernetesResource expected =
                    yaml.unmarshal(missing.expectedYaml(), GenericKubernetesResource.class);
            assertThat(expected.getKind()).isEqualTo("DeviceClass");
            assertThat(expected.getMetadata().getName()).isEqualTo(ID);
            assertThat(missing.expression()).contains("gpu.nvidia.com", "31Gi", "32Gi");
            assertThat(api.posted(CLASSES)).isNull();
            assertThatThrownBy(() -> ctl.repairDeviceClass(new GpuDeviceClass.Query("c","external")))
                    .hasMessageContaining("未发现");
            api.get(CLASSES + "/" + ID, Map.of("metadata", Map.of("name", ID)));
            assertThat(ctl.deviceClass(QUERY).getData().state()).isEqualTo("CLASS_CONFLICT");
            assertThatThrownBy(() -> ctl.repairDeviceClass(QUERY)).hasMessageContaining("冲突");
            assertThat(api.posted(CLASSES)).isNull();
            api.absent(CLASSES + "/" + ID);
            api.post(CLASSES, Map.of("kind","DeviceClass","apiVersion","resource.k8s.io/v1","metadata",Map.of("name",ID)));
            ctl.repairDeviceClass(QUERY);
            GenericKubernetesResource actual = yaml.unmarshal(api.posted(CLASSES), GenericKubernetesResource.class);
            assertThat(actual.getAdditionalProperties()).isEqualTo(expected.getAdditionalProperties());
            api.get(CLASSES + "/" + ID, actual);
            GpuDeviceClass.Detail ready = ctl.deviceClass(QUERY).getData();
            assertThat(ready.state()).isEqualTo("READY");
            assertThat(ready.actualYaml()).contains(ID, "platform-gpu");
            ctl.repairDeviceClass(QUERY);
            assertThat(api.posted(QUOTAS)).isNull();
        }
    }

    @Test void missingConflictAndUnknownRemainDistinctAndOnlyMatchingQuotaKeysAreIncluded() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            NodeDTO node = new NodeDTO();
            node.setGpu(new NodeGpuDTO());
            NodeGpuDTO.Resource gpu = new NodeGpuDTO.Resource();
            gpu.setProduct("NVIDIA GeForce RTX 5090 D");
            gpu.setDriver("gpu.nvidia.com");
            gpu.setNominalGb(32L);
            node.getGpu().getResources().put(DraInventory.PREFIX + ID, gpu);
            api.get(CLASSES, Map.of("items", List.of()));
            api.get(QUOTAS, new ResourceQuotaListBuilder()
                    .addNewItem().withNewMetadata().withName("external").withNamespace("movie").endMetadata()
                    .withNewSpec().addToHard(KEY,new Quantity("2")).endSpec()
                    .withNewStatus().addToUsed(KEY,new Quantity("1")).endStatus().endItem()
                    .addNewItem().withNewMetadata().withName("other").withNamespace("test").endMetadata()
                    .withNewSpec().addToHard(KEY+"-other",new Quantity("9")).endSpec().endItem().build());
            GpuDeviceClass.Summary summary =
                    GpuDeviceClassOperations.inventory(api.client, List.of(node)).classes().get(ID);
            assertThat(summary.state()).isEqualTo("CLASS_MISSING");
            assertThat(summary.quotasKnown()).isTrue();
            assertThat(summary.quotas()).containsExactly(new GpuDeviceClass.Quota("movie","external",false,2L,1L));
            api.get(CLASSES, Map.of("items",List.of(Map.of("metadata",Map.of("name",ID)))));
            api.forbid(QUOTAS);
            GpuDeviceClass.Summary conflict =
                    GpuDeviceClassOperations.inventory(api.client,List.of(node)).classes().get(ID);
            assertThat(conflict.state()).isEqualTo("CLASS_CONFLICT");
            assertThat(conflict.quotasKnown()).isFalse();
            api.forbid(CLASSES);
            assertThat(GpuDeviceClassOperations.inventory(api.client,List.of(node)).classes().get(ID).state())
                    .isEqualTo("CLASS_UNKNOWN");
        }
    }

    @Test void cleanupPermissionsAreSeededForAdmin() throws Exception {
        for (String file : List.of("install.sql","migration/V2026_12_19_3__gpu_device_class_cleanup.sql")) {
            String sql = Files.readString(Path.of("../platform-data/src/main/resources/db",file));
            for (String suffix : List.of("check","delete")) {
                assertThat(sql).contains("'/nodes/gpu-device-class/" + suffix + "','POST','platform:cluster:manage'",
                        "'builtin_role_admin','perm_gpu_dc_" + suffix + "'");
            }
        }
    }
}

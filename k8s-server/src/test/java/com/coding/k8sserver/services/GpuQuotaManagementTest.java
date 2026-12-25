package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuNativeQuota;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证命名空间 GPU 配额的查询和更新。 */
class GpuQuotaManagementTest {
    private static final String ID = "nvidia-geforce-rtx-5090-d-32gb";
    private static final String LIMIT = "requests.deviceclass.resource.kubernetes.io/" + ID;
    private static final String API = "/apis/resource.k8s.io/v1/";
    private static final String QUOTAS = "/api/v1/namespaces/demo/resourcequotas";
    private static final Query QUERY = new Query("cluster", "demo");

    /** 贯穿设备类创建、原生配额写入和实际用量读取。 */
    @Test void createsClassAndNativeQuotaThenReadsUsageEvenWhenSupplyDisappears() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
            when(clients.getAdminClient("cluster")).thenReturn(api.client);
            GpuQuotaManagement service = new GpuQuotaManagement(clients);
            api.get("/api/v1/namespaces/demo", new NamespaceBuilder().withNewMetadata()
                    .withName("demo").withUid("uid").endMetadata().build());
            api.get("/api/v1/nodes", new NodeListBuilder().withNewMetadata().withResourceVersion("1").endMetadata().addNewItem().withNewMetadata()
                    .withName("gpu").endMetadata().withNewStatus()
                    .addNewCondition().withType("Ready").withStatus("True").endCondition()
                    .withNewNodeInfo().withOperatingSystem("linux").withContainerRuntimeVersion("containerd://2.4.3")
                    .endNodeInfo().endStatus().endItem().build());
            Map<String, Object> spec = Map.of("driver", "gpu.nvidia.com", "nodeName", "gpu",
                    "pool", Map.of("name","gpu","generation",1,"resourceSliceCount",1),
                    "devices",List.of(Map.of("name","card","attributes",Map.of(
                            "productName",Map.of("string","NVIDIA GeForce RTX 5090 D"),"type",Map.of("string","gpu")),
                            "capacity",Map.of("memory",Map.of("value","32579Mi")))));
            api.get(API + "resourceslices", Map.of("items",List.of(Map.of("metadata", Map.of("name","gpu"),"spec",spec))));
            GpuNamespaceQuota.Change change = new Change("cluster","demo","uid",0L,Map.of(ID,BigDecimal.ONE),List.of());
            GpuNamespaceQuota.View before = service.read(QUERY);
            assertThat(before.state()).isEqualTo("UNMANAGED");
            assertThat(before.rows().getFirst().product()).isEqualTo("NVIDIA GeForce RTX 5090 D");
            assertThat(before.rows().getFirst().nominalGb()).isEqualTo(32L);
            String classes = API + "deviceclasses";
            assertThat(service.options(new Query("cluster",null)).rows().getFirst().allocatable()).isOne();
            assertThat(service.options(QUERY).rows().getFirst().allocatable()).isOne();
            GpuNamespaceQuota.Change tooMany =
                    new Change("cluster","demo","uid",0L,Map.of(ID,BigDecimal.TWO),List.of());
            assertThatThrownBy(() -> service.apply(tooMany)).hasMessageContaining("集群可分配总量 1 张");
            assertThat(api.posted(classes)).isNull();
            assertThat(api.posted(QUOTAS)).isNull();
            api.get(classes+"/"+ID,Map.of("metadata",Map.of("name",ID)));
            assertThatThrownBy(() -> service.apply(change)).hasMessageContaining("DeviceClass");
            assertThat(api.posted(QUOTAS)).isNull();
            api.absent(classes+"/"+ID);
            api.post(classes,Map.of("kind","DeviceClass","apiVersion","resource.k8s.io/v1","metadata",Map.of("name",ID)));
            api.post(QUOTAS, new ResourceQuotaBuilder().withNewMetadata().withName(GpuNativeQuota.NAME).endMetadata().build());
            service.apply(change);
            assertThat(api.posted(classes)).contains("gpu.nvidia.com","31Gi","32Gi","NVIDIA GeForce RTX 5090 D");
            ResourceQuota quota = new KubernetesSerialization().unmarshal(api.posted(QUOTAS), ResourceQuota.class);
            assertThat(quota.getSpec().getHard()).containsOnlyKeys(LIMIT);
            assertThat(GpuNativeQuota.isDedicated(quota)).isTrue();
            String path = QUOTAS + "/" + GpuNativeQuota.NAME;
            GenericKubernetesResource desired =
                    new KubernetesSerialization().unmarshal(api.posted(classes), GenericKubernetesResource.class);
            api.get(classes,Map.of("items",List.of(desired)));
            api.get(path,quota);
            assertThat(service.read(QUERY).state()).isEqualTo("PENDING");
            quota.setStatus(new ResourceQuotaStatusBuilder().withHard(quota.getSpec().getHard())
                    .addToUsed(LIMIT,new Quantity("1")).build());
            api.get(path,quota);
            assertThat(service.read(QUERY).rows().getFirst().remaining()).isZero();
            assertThatThrownBy(() -> service.apply(change)).hasMessageContaining("版本");
            // demo 已用完唯一一张卡，另一个命名空间仍可获批 1 张。
            api.get("/api/v1/namespaces/other", new NamespaceBuilder().withNewMetadata()
                    .withName("other").withUid("other-uid").endMetadata().build());
            String other = "/api/v1/namespaces/other/resourcequotas";
            api.post(other, quota);
            api.get(classes+"/"+ID, desired);
            service.apply(new Change("cluster","other","other-uid",0L,Map.of(ID,BigDecimal.ONE),List.of()));
            assertThat(api.posted(other)).contains(LIMIT);
            api.absent(classes+"/"+ID);
            quota.getStatus().getUsed().put(LIMIT,new Quantity("0"));
            api.get(path,quota);
            assertThat(service.read(QUERY).rows().getFirst().remaining()).isOne();
            assertThat(service.read(QUERY).rows().getFirst().mode()).isEqualTo("DRA");
            api.get(classes,Map.of("items",List.of()));
            GpuNamespaceQuota.View missing = service.read(QUERY);
            assertThat(missing.state()).isEqualTo("EFFECTIVE");
            assertThat(missing.rows().getFirst().mode()).isEqualTo("CLASS_MISSING");
            assertThat(missing.rows().getFirst().hard()).isOne();
            assertThat(missing.rows().getFirst().used()).isZero();
            GpuNamespaceQuota.Change repair =
                    new Change("cluster","demo","uid",missing.revision(),Map.of(ID,BigDecimal.ONE),List.of());
            api.get(classes,Map.of("items",List.of(desired)));
            assertThat(service.apply(repair).rows().getFirst().mode()).isEqualTo("DRA");
            api.get(API+"resourceslices", Map.of("items",List.of()));
            GpuNamespaceQuota.Row retired = service.read(QUERY).rows().getFirst();
            assertThat(retired.mode()).isEqualTo("UNAVAILABLE");
            assertThat(retired.product()).isEqualTo("NVIDIA GeForce RTX 5090 D");
            assertThat(retired.nominalGb()).isEqualTo(32L);
            assertThat(retired.allocatable()).isZero();
            api.get(API+"resourceslices", Map.of("items",List.of(Map.of("metadata", Map.of("name","gpu"),"spec",spec))));
            desired.setAdditionalProperty("spec",Map.of("selectors",List.of()));
            api.get(classes,Map.of("items",List.of(desired)));
            api.get(classes+"/"+ID,desired);
            assertThat(service.read(QUERY).rows().getFirst().mode()).isEqualTo("CLASS_CONFLICT");
            assertThatThrownBy(() -> service.apply(repair)).hasMessageContaining("DeviceClass");
            assertThat(api.written("PUT",classes+"/"+ID)).isNull();
            assertThat(service.options(new Query("cluster",null)).rows().getFirst().mode()).isEqualTo("CLASS_CONFLICT");
            api.forbid(classes);
            assertThat(service.read(QUERY).rows().getFirst().mode()).isEqualTo("CLASS_UNKNOWN");
            api.get(API+"resourceslices", Map.of("items",List.of()));
            GpuNamespaceQuota.Row unavailable = service.read(QUERY).rows().getFirst();
            assertThat(unavailable.mode()).isEqualTo("UNAVAILABLE");
            assertThat(unavailable.product()).isNull();
            assertThat(unavailable.nominalGb()).isNull();
            assertThat(unavailable.hard()).isOne();
            assertThat(unavailable.allocatable()).isZero();
            assertThat(service.options(QUERY).rows().getFirst().allocatable()).isZero();
            api.forbid(API+"resourceslices");
            assertThat(service.read(QUERY).rows().getFirst().allocatable()).isNull();
            assertThat(api.written("PUT",path)).isNull();
        }
    }
}

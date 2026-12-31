package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.DraView;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.PodDTO;
import com.coding.k8score.converter.impl.core.CoreV1PodConverter;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8score.operations.core.CoreV1PodOperations;
import com.coding.k8score.operations.core.DraInventory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 验证节点详情对当前设备切片和设备归属的筛选。 */
class DraDetailsTest {
    private static final String SLICES = "/apis/resource.k8s.io/v1/resourceslices";
    private static final String POD = "/api/v1/namespaces/movie/pods/job";
    private static final String CLAIM = "/apis/resource.k8s.io/v1/namespaces/movie/resourceclaims/auto-123";
    private static final String KEY = DraInventory.PREFIX + "rtx-32gb";
    private static final String DRIVER = "gpu.nvidia.com";

    private static Map<String, Object> slice(String node, int generation, int expected) {
        Map<String, Object> device = Map.of("name", "gpu-0", "attributes", Map.of("gpu.nvidia.com/uuid", Map.of("string", "GPU-A"),
                "type", Map.of("string", "gpu"), "productName", Map.of("string", "RTX")),
                "capacity", Map.of("memory", Map.of("value", "32579Mi")));
        return Map.of("metadata", Map.of("name", node + "-" + generation),
                "spec", Map.of("nodeName", node, "driver", DRIVER, "devices", List.of(device),
                        "pool", Map.of("name", node, "generation", generation, "resourceSliceCount", expected)));
    }

    @Test void nodeDetailShowsOnlyCurrentPoolGenerationAndLocalDevices() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get(SLICES, Map.of("items", List.of(slice("gpu", 2, 1), slice("gpu", 1, 1), slice("other", 1, 1))));
            NodeDTO node = new NodeDTO();
            node.setName("gpu");
            DraInventory.populateDetail(api.client, node);
            assertThat(node.getResourceSlices().items()).containsExactly(new DraView.Slice(
                    "gpu-2", DRIVER, "gpu", 2, 1, 1,
                    List.of(new DraView.Device("gpu-0", "gpu", "RTX", "GPU-A", "32579Mi", "WHOLE"))));
            assertThat(node.getGpu().getResources().get(KEY).getCapacity()).isEqualTo(1L);
        }
    }

    @Test void incompletePoolIsVisibleButDoesNotContributeCapacity() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            NodeDTO node = new NodeDTO();
            node.setName("gpu");
            api.get(SLICES, Map.of("items", List.of(slice("gpu", 1, 1), slice("gpu", 2, 2))));
            DraInventory.populateDetail(api.client, node);
            assertThat(node.getResourceSlices().items()).singleElement().satisfies(item -> {
                assertThat(item.received()).isEqualTo(1);
                assertThat(item.expected()).isEqualTo(2);
                assertThat(item.devices().getFirst().state()).isEqualTo("INCOMPLETE");
            });
            assertThat(node.getGpu()).isNull();
            api.forbid(SLICES);
            DraInventory.populateDetail(api.client, node);
            assertThat(node.getResourceSlices()).isEqualTo(new DraView.Slices("FORBIDDEN", List.of()));
        }
    }

    private static CoreV1PodOperations pod(KubernetesApiFixture api, boolean gpu, boolean assigned) {
        Map<String, Object> container =
                Map.of("name", "cuda", "resources", Map.of("limits", Map.of(gpu ? KEY : "cpu", "1")));
        Map<String, Object> extended = Map.of("resourceClaimName", "auto-123", "requestMappings", List.of(
                Map.of("containerName", "cuda", "resourceName", KEY, "requestName", "req-0")));
        api.get(POD, Map.of("apiVersion", "v1", "kind", "Pod",
                "metadata", Map.of("namespace", "movie", "name", "job", "uid", "current"),
                "spec", Map.of("nodeName", "gpu", "containers", List.of(container)),
                "status", assigned ? Map.of("phase", "Running", "extendedResourceClaimStatus", extended)
                        : Map.of("phase", "Pending")));
        return new CoreV1PodOperations(api.client, new CoreV1PodConverter());
    }

    private static void claim(KubernetesApiFixture api, String owner, String consumer) {
        Map<String, String> result = Map.of("driver", DRIVER, "pool", "gpu", "device", "gpu-0", "request", "req-0");
        api.get(CLAIM, Map.of("apiVersion", "resource.k8s.io/v1", "kind", "ResourceClaim",
                "metadata", Map.of("name", "auto-123", "namespace", "movie", "ownerReferences",
                        List.of(Map.of("apiVersion", "v1", "kind", "Pod", "uid", owner, "name", "job"))),
                "status", Map.of("reservedFor", List.of(Map.of("resource", "pods", "name", "job", "uid", consumer)),
                        "allocation", Map.of("devices", Map.of("results", List.of(result))))));
    }

    @Test void generatedClaimUsesSchedulerMappingAndChecksBothOwnerAndReservation() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            CoreV1PodOperations ops = pod(api, true, true);
            claim(api, "current", "current");
            DraView.Claim actual = ops.get("movie", "job").getResourceClaims().getFirst();
            assertThat(actual.state()).isEqualTo("ALLOCATED");
            assertThat(actual.requests()).containsExactly(new DraView.Request("cuda", KEY, "req-0", "1"));
            assertThat(actual.devices()).containsExactly(new DraView.Allocation("req-0", DRIVER, "gpu", "gpu-0"));
            claim(api, "old", "current");
            DraView.Claim stale = ops.get("movie", "job").getResourceClaims().getFirst();
            assertThat(stale.state()).isEqualTo("UNVERIFIED");
            assertThat(stale.devices()).isEmpty();
            claim(api, "current", "old");
            DraView.Claim released = ops.get("movie", "job").getResourceClaims().getFirst();
            assertThat(released.state()).isEqualTo("NOT_RESERVED");
            assertThat(released.devices()).isEmpty();
        }
    }

    @Test void podRemainsReadableWithoutClaimOrPermission() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            assertThat(pod(api, false, false).get("movie", "job").getResourceClaims()).isEmpty();
            assertThat(pod(api, true, false).get("movie", "job").getResourceClaims().getFirst().state()).isEqualTo("WAITING");
            CoreV1PodOperations ops = pod(api, true, true);
            api.forbid(CLAIM);
            assertThat(ops.get("movie", "job").getResourceClaims().getFirst().state()).isEqualTo("FORBIDDEN");
            api.absent(CLAIM);
            assertThat(ops.get("movie", "job").getResourceClaims().getFirst().state()).isEqualTo("MISSING");
        }
    }

    @Test @SuppressWarnings("unchecked")
    void nodePodEntryChecksNodeAndDoesNotListAllPods() {
        KubernetesOperationsFactory factory = mock(KubernetesOperationsFactory.class);
        NamespacedOperations<PodDTO> pods = mock(NamespacedOperations.class);
        when(factory.<PodDTO>getAdminNamespacedOperation(ResourceType.POD, "c")).thenReturn(pods);
        NodeController controller =
                new NodeController(factory, mock(ResourceAccessResolver.class), mock(KubernetesClientFactory.class));
        PodDTO pod = new PodDTO();
        pod.setNodeName("gpu");
        when(pods.get("movie", "job")).thenReturn(pod);
        assertThat(controller.pods("other", "c", "movie", "job").getData()).isEmpty();
        assertThat(controller.pods("gpu", "c", "movie", "job").getData()).containsExactly(pod);
        verify(pods, times(2)).get("movie", "job");
        verifyNoMoreInteractions(pods);
    }

    @Test void explicitAndTemplateClaimsResolveWithinPodNamespace() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            CoreV1PodOperations ops = new CoreV1PodOperations(api.client, new CoreV1PodConverter());
            Map<String, Object> container = Map.of("name", "worker", "resources", Map.of("claims",
                    List.of(Map.of("name", "shared", "request", "req-0"), Map.of("name", "created"))));
            List<Map<String, String>> refs = List.of(Map.of("name", "shared", "resourceClaimName", "auto-123"),
                    Map.of("name", "created", "resourceClaimTemplateName", "template"));
            api.get(POD, Map.of("apiVersion", "v1", "kind", "Pod",
                    "metadata", Map.of("namespace", "movie", "name", "job", "uid", "current"),
                    "spec", Map.of("containers", List.of(container), "resourceClaims", refs),
                    "status", Map.of("phase", "Pending", "resourceClaimStatuses",
                            List.of(Map.of("name", "created", "resourceClaimName", "from-template")))));
            claim(api, "another-owner", "current");
            api.get("/apis/resource.k8s.io/v1/namespaces/movie/resourceclaims/from-template",
                    Map.of("apiVersion", "resource.k8s.io/v1", "kind", "ResourceClaim",
                            "metadata", Map.of("name", "from-template", "namespace", "movie",
                                    "ownerReferences", List.of(Map.of("apiVersion", "v1", "kind", "Pod",
                                            "name", "job", "uid", "current")))));
            List<DraView.Claim> claims = ops.get("movie", "job").getResourceClaims();
            assertThat(claims).extracting(DraView.Claim::state).containsExactly("ALLOCATED", "PENDING");
            assertThat(claims.getFirst().requests()).containsExactly(new DraView.Request("worker", "shared", "req-0", null));
            assertThat(claims.getLast().name()).isEqualTo("from-template");
        }
    }

    @Test void truncatedSliceListIsNeverTreatedAsComplete() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            NodeDTO node = new NodeDTO();
            node.setName("gpu");
            api.get(SLICES, Map.of("metadata", Map.of("continue", "next"), "items", List.of(slice("gpu", 1, 1))));
            DraInventory.populateDetail(api.client, node);
            assertThat(node.getResourceSlices()).isEqualTo(new DraView.Slices("INCOMPLETE", List.of()));
            assertThat(node.getGpu()).isNull();
        }
    }

    /** 同一代的两张切片均可见，同名设备只贡献一次容量和一条详情。 */
    @Test
    void duplicateDevicesAcrossSlicesCountOncePerGeneration() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            Map<String, Object> first = slice("gpu", 2, 2);
            Map<String, Object> second = Map.of("metadata", Map.of("name", "other-slice"), "spec", first.get("spec"));
            api.get(SLICES, Map.of("items", List.of(first, second)));
            NodeDTO node = new NodeDTO();
            node.setName("gpu");
            DraInventory.populateDetail(api.client, node);
            assertThat(node.getResourceSlices().items()).hasSize(2);
            assertThat(node.getResourceSlices().items().getFirst().devices()).hasSize(1);
            assertThat(node.getResourceSlices().items().getLast().devices()).isEmpty();
            assertThat(node.getGpu().getResources().get(KEY).getCapacity()).isOne();
        }
    }
}

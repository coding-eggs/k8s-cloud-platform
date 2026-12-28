package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ClusterAggregateDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.admin.AdminClusterKeyRequest;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.core.ClusterAggregationOperations;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.K8sProvisioningService;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 用真实 Fabric8 客户端访问本地模拟服务，验证集群聚合的访问边界与空命名空间响应。 */
class ClusterAggregationRouteTest {
    private final KubernetesOperationsFactory operations = mock(KubernetesOperationsFactory.class);
    private final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    private final ClusterAdminController controller =
            new ClusterAdminController(mock(K8sProvisioningService.class), operations, access);

    /** 资源清单都为空时，只有读取集群级 Namespace 列表才能得到正确的总数和明细。 */
    @Test
    void emptyNamespacesSurviveAggregationAndSerialization() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            stubResourceLists(api);
            api.get("/api/v1/namespaces", Map.of("apiVersion", "v1", "kind", "NamespaceList", "items", List.of(
                    Map.of("metadata", Map.of("name", "team-b")), Map.of("metadata", Map.of("name", "team-a")))));
            when(operations.getClusterAggregationOperation("c1"))
                    .thenReturn(new ClusterAggregationOperations(api.client));

            ClusterAggregateDTO result = controller.resourceAggregate(request()).getData();

            InOrder boundary = inOrder(access, operations);
            boundary.verify(access).assertClusterAccess("c1");
            boundary.verify(operations).getClusterAggregationOperation("c1");
            // 回读接口载荷，核对 API 写入缓存前依赖的总数、名单、切片和零值。
            JsonMapper mapper = JsonMapper.builder().build();
            byte[] payload = mapper.writeValueAsBytes(result);
            ClusterAggregateDTO received = mapper.readValue(payload, ClusterAggregateDTO.class);
            assertThat(received.getTotal().getNamespaceCount()).isEqualTo(2);
            assertThat(received.getTotal().getPodCount()).isZero();
            assertThat(received.getNamespaces()).extracting(NamespaceStatDTO::getNamespace)
                    .containsExactly("team-a", "team-b");
            assertThat(received.getNamespaceSnapshots()).extracting(row -> row.getStat().getNamespace())
                    .containsExactly("team-a", "team-b");
            assertThat(received.getNamespaceSnapshots()).allSatisfy(row -> {
                assertThat(row.getStat().getPodCount()).isZero();
                assertThat(row.getStat().getQuotaCpuHard()).isNull();
                assertThat(row.getUnhealthyWorkloads()).isEmpty();
            });
        }
    }

    /** 读取名单被拒时保留集群错误，不将缺数伪装成零个命名空间。 */
    @Test
    void deniedNamespaceListDoesNotProduceAnEmptyAggregate() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            stubResourceLists(api);
            api.forbid("/api/v1/namespaces");
            when(operations.getClusterAggregationOperation("c1"))
                    .thenReturn(new ClusterAggregationOperations(api.client));

            assertThatThrownBy(() -> controller.resourceAggregate(request()))
                    .isInstanceOfSatisfying(KubernetesClientException.class,
                            e -> assertThat(e.getCode()).isEqualTo(403));
        }
    }

    /** 无集群访问权限时，在获取管理客户端前停止。 */
    @Test
    void clusterAccessIsCheckedBeforeObtainingAdminOperations() {
        IllegalStateException denied = new IllegalStateException("集群不可访问");
        doThrow(denied).when(access).assertClusterAccess("c1");

        assertThatThrownBy(() -> controller.resourceAggregate(request())).isSameAs(denied);
        verifyNoInteractions(operations);
    }

    private static AdminClusterKeyRequest request() {
        AdminClusterKeyRequest request = new AdminClusterKeyRequest();
        request.setClusterId("c1");
        return request;
    }

    /** 只开放集群级清单和版本查询，任何逐命名空间请求都会返回 404。 */
    private static void stubResourceLists(KubernetesApiFixture api) {
        api.get("/version", Map.of("gitVersion", "v1.32.0"));
        Map<String, String> resources = Map.of("pods", "PodList", "services", "ServiceList",
                "resourcequotas", "ResourceQuotaList", "persistentvolumeclaims", "PersistentVolumeClaimList",
                "persistentvolumes", "PersistentVolumeList", "nodes", "NodeList");
        resources.forEach((path, kind) -> api.get("/api/v1/" + path,
                Map.of("apiVersion", "v1", "kind", kind, "items", List.of())));
        Map<String, String> workloads = Map.of("deployments", "DeploymentList",
                "statefulsets", "StatefulSetList", "daemonsets", "DaemonSetList");
        workloads.forEach((path, kind) -> api.get("/apis/apps/v1/" + path,
                Map.of("apiVersion", "apps/v1", "kind", kind, "items", List.of())));
    }
}

package com.coding.platformapi.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.StorageClassDTO;
import com.coding.platformapi.k8s.K8sClient;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证监控数据卷的独立配置和存储限制。 */
class MonitoringStorageTest {
    private final List<ReleaseSpec> releases = new ComponentRecipeCatalog()
            .recipeOf("prometheus-operator", "MANAGEMENT").releases();
    private final K8sClient client = mock(K8sClient.class);

    @Test
    void managementIncludesThreeIndependentThanosVolumes() {
        ReleaseSpec spec =
                releases.stream().filter(r -> "platform-thanos".equals(r.releaseName())).findFirst().orElseThrow();
        for (String name : List.of("compactor", "storegateway", "receive")) {
            assertThat(spec.editableValues()).containsEntry(name + ".persistence.size", "10Gi")
                    .containsEntry(name + ".persistence.storageClass", "").containsEntry(name + ".nodeSelector", "");
        }
        assertThat(spec.editableValues()).doesNotContainKey("query.nodeSelector");
    }

    @Test
    void usesLiteralHostnameLabelAndChecksSelectedNode() {
        NodeDTO node = new NodeDTO();
        node.setLabels(Map.of("kubernetes.io/hostname", "host-a", "kubernetes.io/os", "linux"));
        node.setName("other-name");
        node.setStatus("True");
        when(client.list(any(NodeDTO.class))).thenReturn(List.of(node));
        StorageClassDTO sc = new StorageClassDTO();
        sc.setName("local-client");
        when(client.list(any(StorageClassDTO.class))).thenReturn(List.of(sc));
        String key = "receive.nodeSelector";
        Map<String, Object> edits = Map.of(key, "host-a", "receive.persistence.storageClass", "local-client",
                "receive.persistence.size", "15Gi");
        MonitoringStorage.check(releases, edits, Map.of(), "c1", client);
        Object value = MonitoringStorage.chartValue(key, "host-a");
        assertThat(value).isEqualTo(Map.of("kubernetes.io/hostname", "host-a"));
        assertThat(MonitoringStorage.displayValue(key, value)).isEqualTo("host-a");
        node.setUnschedulable(true);
        assertThatThrownBy(() -> MonitoringStorage.check(releases, edits, Map.of(), "c1", client))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void retryCanRevertToAutomaticPlacementAndDefaultClass() {
        LinkedHashMap<String, String> selector =
                new LinkedHashMap<>(Map.of("kubernetes.io/hostname", "old", "zone", "east"));
        LinkedHashMap<String, String> storage = new LinkedHashMap<>(Map.of("storageClass", "local", "size", "20Gi"));
        Map<String, Map<String, Object>> retry = Map.of("platform-thanos", Map.of("receive",
                Map.of("nodeSelector", selector, "persistence", storage)));
        MonitoringStorage.clearRetrySelections(retry, Map.of("receive.nodeSelector", "", "receive.persistence.storageClass", ""));
        assertThat(selector).containsOnly(entry("zone", "east"));
        assertThat(storage).containsOnly(entry("size", "20Gi"));
    }

    @Test
    void rejectsInvalidRequestsAndChangesToExistingVolumes() {
        for (String size : List.of("0Gi", "1", "bad")) {
            assertThatThrownBy(() -> MonitoringStorage.check(releases, Map.of("receive.persistence.size", size),
                    Map.of(), "c1", client)).isInstanceOf(CloudPlatformException.class);
        }
        Map<String, Map<String, Object>> previous = Map.of("platform-thanos",
                Map.of("receive", Map.of("nodeSelector", Map.of("kubernetes.io/hostname", "master"))));
        MonitoringStorage.check(releases, Map.of("receive.nodeSelector", "master"), previous, "c1", client);
        for (String key : List.of("receive.persistence.storageClass", "receive.nodeSelector", "receive.persistence.size")) {
            assertThatThrownBy(() -> MonitoringStorage.check(releases, Map.of(key, "changed"), previous, "c1", client))
                    .hasMessageContaining("迁移");
        }
        verifyNoInteractions(client);
    }

    /** 同一批的多个卷共享查询结果，二次校验重新查询，不能跨请求复用。 */
    @Test
    void lookupIsLazyAndScopedToOneValidation() {
        NodeDTO node = new NodeDTO();
        node.setStatus("True");
        node.setLabels(Map.of("kubernetes.io/hostname", "host", "kubernetes.io/os", "linux"));
        StorageClassDTO storage = new StorageClassDTO();
        storage.setName("local");
        when(client.list(any(NodeDTO.class))).thenReturn(List.of(node));
        when(client.list(any(StorageClassDTO.class))).thenReturn(List.of(storage));
        Map<String, Object> edits = Map.of("receive.nodeSelector", "host", "compactor.nodeSelector", "host",
                "storegateway.persistence.storageClass", "local", "receive.persistence.storageClass", "local");
        MonitoringStorage.check(releases, Map.of("receive.persistence.size", "10Gi"), Map.of(), "c", client);
        verifyNoInteractions(client);

        MonitoringStorage.check(releases, edits, Map.of(), "c", client);
        verify(client).list(any(NodeDTO.class));
        verify(client).list(any(StorageClassDTO.class));
        MonitoringStorage.check(releases, edits, Map.of(), "c", client);
        verify(client, times(2)).list(any(NodeDTO.class));
        verify(client, times(2)).list(any(StorageClassDTO.class));
    }
}

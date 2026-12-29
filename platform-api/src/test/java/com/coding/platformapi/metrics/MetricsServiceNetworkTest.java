package com.coding.platformapi.metrics;

import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.metrics.dto.MetricSeries;
import com.coding.platformapi.metrics.dto.MetricSeriesResponse;
import com.coding.platformapi.metrics.dto.NamespaceMetricsRequest;
import com.coding.platformapi.metrics.dto.WorkloadMetricsRequest;
import com.coding.platformapi.metrics.labels.MetricLabels;
import com.coding.platformapi.metrics.model.PromResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 检查实际发往 Thanos 的查询，防止网络流量沿用磁盘设备过滤条件。 */
class MetricsServiceNetworkTest {

    private final K8sClusterMapper clusters = mock(K8sClusterMapper.class);
    private final ThanosQueryClient thanos = mock(ThanosQueryClient.class);
    private final MetricsService service = new MetricsService(clusters, thanos, mock(K8sClient.class));
    private final WorkloadMetricsRequest pod = new WorkloadMetricsRequest();
    private final NamespaceMetricsRequest namespace = new NamespaceMetricsRequest();

    @BeforeEach
    void prepare() {
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterName("prod");
        when(clusters.selectByPrimaryKey("c1")).thenReturn(cluster);
        pod.setClusterId("c1");
        pod.setNamespace("orders");
        pod.setName("api-0");
        pod.setStart(60);
        pod.setEnd(180);
        namespace.setClusterId("c1");
        namespace.setNamespace("orders");
        namespace.setStart(60);
        namespace.setEnd(180);
    }

    @AfterEach
    void close() {
        service.close();
    }

    @Test
    void podTrafficUsesOnlyTheSelectedPodWithinItsNamespace() {
        returnTrafficSamples();
        MetricSeriesResponse response = service.podNetwork(pod);

        assertTraffic(response);
        assertThat(trafficQueries()).allSatisfy(query ->
                assertThat(query).contains("pod=\"api-0\""));
    }

    @Test
    void namespaceTrafficAggregatesPodsWithoutSelectingDiskDevices() {
        returnTrafficSamples();
        MetricSeriesResponse response = service.namespaceNetwork(namespace);

        assertTraffic(response);
        assertThat(trafficQueries()).allSatisfy(query ->
                assertThat(query).contains("pod!=\"\"", "container!=\"POD\"").doesNotContain("pod=\""));
    }

    /** 磁盘读写仍只统计指定设备，不能随网络查询一起删除过滤条件。 */
    @Test
    void podAndNamespaceDiskQueriesStillFilterBlockDevices() {
        service.podDisk(pod);
        service.namespaceDisk(namespace);

        assertThat(queries(4)).allSatisfy(query ->
                assertThat(query).contains("container_fs_", "device=~\"/dev/dm-.*\""));
    }

    private void returnTrafficSamples() {
        when(thanos.queryRange(contains("container_network_receive_bytes_total"), eq(60L), eq(180L),
                eq(15), eq(MetricLabels.class))).thenReturn(sample("12"));
        when(thanos.queryRange(contains("container_network_transmit_bytes_total"), eq(60L), eq(180L),
                eq(15), eq(MetricLabels.class))).thenReturn(sample("34"));
    }

    private static List<PromResult<MetricLabels>> sample(String value) {
        PromResult<MetricLabels> result = new PromResult<>();
        result.setValues(List.of(List.of("120", value)));
        return List.of(result);
    }

    private static void assertTraffic(MetricSeriesResponse response) {
        assertThat(response.getUnit()).isEqualTo("字节/秒");
        assertThat(response.getSeries()).extracting(MetricSeries::getLegend).containsExactly("RX", "TX");
        assertThat(response.getSeries()).extracting(series -> series.getPoints().getFirst().getValue())
                .containsExactly(12.0, 34.0);
    }

    private List<String> trafficQueries() {
        List<String> queries = queries(2);
        assertThat(queries).allSatisfy(query -> {
            assertThat(query).contains("sum(rate(container_network_", "cluster_name=\"prod\"",
                    "namespace=\"orders\"", "[2m]").doesNotContain("device");
            // Thanos 客户端发送前还会按租户分配改写选择器，收发两个方向都必须保留分配范围。
            String restricted = TenantMetricScope.restrict(query, "prod/orders/allocation-a");
            assertThat(restricted).contains("rate(platform_alloc:container_network_",
                    "platform_scope=~\"prod/orders/allocation-a\"", "cluster_name=\"prod\"",
                    "namespace=\"orders\"").doesNotContain("device");
        });
        return queries;
    }

    private List<String> queries(int count) {
        ArgumentCaptor<String> query = ArgumentCaptor.forClass(String.class);
        verify(thanos, times(count)).queryRange(query.capture(), eq(60L), eq(180L), eq(15), eq(MetricLabels.class));
        return query.getAllValues();
    }
}

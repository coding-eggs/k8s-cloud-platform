package com.coding.platformapi.metrics;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 核对六条网格拓扑 PromQL 模板的指标、过滤条件与参数位置。 */
class MeshTopologyQueryTest {

    @Test
    void theEdgeQueryGroupsByBothEndsOfTheCall() {
        String sql = MetricQuery.MESH_TOPOLOGY_EDGES.sql();
        assertThat(sql).contains("istio_requests_total");
        assertThat(sql).contains("sum by (source_workload, destination_workload");
        assertThat(sql).contains("rate(");
    }

    @Test
    void noQueryFiltersOnTheDestinationReporter() {
        // ⚠️ 实测：本集群只有 reporter=source(网关) 与 reporter=waypoint，
        // 照抄网上的 reporter="destination" 会查出空图。
        for (MetricQuery q : new MetricQuery[]{
                MetricQuery.MESH_TOPOLOGY_EDGES, MetricQuery.MESH_TOPOLOGY_ERRORS,
                MetricQuery.MESH_TOPOLOGY_LATENCY, MetricQuery.MESH_TOPOLOGY_L4_EDGES}) {
            assertThat(q.sql()).as(q.name()).doesNotContain("reporter=");
        }
    }

    @Test
    void theL4EdgeQueryUsesBytesNotConnectionCount() {
        // ⚠️ 实测：连接数对长连接（mysql/redis）几乎恒为 0，画出来全是细线；
        // 字节/秒才有区分度（mysql 7.9KB/s、es 1.5KB/s）。
        String sql = MetricQuery.MESH_TOPOLOGY_L4_EDGES.sql();
        assertThat(sql).contains("istio_tcp_sent_bytes_total");
        assertThat(sql).doesNotContain("connections_opened");
    }

    @Test
    void theLatencyQueryUsesTheMillisecondsBucket() {
        // ⚠️ 实测：本集群没有 _seconds 版，也没有不带后缀的裸名。
        String sql = MetricQuery.MESH_TOPOLOGY_LATENCY.sql();
        assertThat(sql).contains("istio_request_duration_milliseconds_bucket");
        assertThat(sql).doesNotContain("duration_seconds");
        assertThat(sql).contains("histogram_quantile(0.95");
    }

    @Test
    void theErrorQueryFiltersOn5xx() {
        assertThat(MetricQuery.MESH_TOPOLOGY_ERRORS.sql()).contains("response_code=~\"5..\"");
    }

    @Test
    void eachTemplateTakesTheSlotsItsCallersFill() {
        // 四条边指标使用集群名、可选的双端命名空间过滤片段和时间窗。
        for (MetricQuery q : new MetricQuery[]{
                MetricQuery.MESH_TOPOLOGY_EDGES, MetricQuery.MESH_TOPOLOGY_ERRORS,
                MetricQuery.MESH_TOPOLOGY_LATENCY, MetricQuery.MESH_TOPOLOGY_L4_EDGES}) {
            long slots = q.sql().chars().filter(c -> c == '%').count();
            assertThat(slots).as(q.name()).isEqualTo(3);
        }
        // 哨兵只按集群查询，waypoint 还使用时间窗，两者都不附加当前命名空间。
        long sentinel = MetricQuery.MESH_TOPOLOGY_SCRAPED.sql().chars().filter(c -> c == '%').count();
        assertThat(sentinel).isEqualTo(1);
        String waypoints = MetricQuery.MESH_TOPOLOGY_WAYPOINTS.sql();
        assertThat(waypoints.chars().filter(c -> c == '%').count()).isEqualTo(2);
        assertThat(waypoints.formatted("prod", "600s"))
                .contains("cluster_name=\"prod\"", "reporter=\"waypoint\"", "[600s]")
                .doesNotContain("source_workload_namespace=", "destination_workload_namespace=");
    }

    @Test
    void everyQueryIsScopedToOneCluster() {
        // Thanos 是全局端点，六路查询都需要限定集群，避免混入其他集群的边、代理或采集状态。
        for (MetricQuery q : new MetricQuery[]{
                MetricQuery.MESH_TOPOLOGY_EDGES, MetricQuery.MESH_TOPOLOGY_ERRORS,
                MetricQuery.MESH_TOPOLOGY_LATENCY, MetricQuery.MESH_TOPOLOGY_L4_EDGES,
                MetricQuery.MESH_TOPOLOGY_SCRAPED, MetricQuery.MESH_TOPOLOGY_WAYPOINTS}) {
            assertThat(q.sql()).as(q.name()).contains("cluster_name=\"%s\"");
        }
    }

    @Test
    void theSentinelIsTrafficIndependent() {
        // 原始模板用代理的构建信息区分未采集与无流量。租户改写后的口径由范围测试另行覆盖。
        assertThat(MetricQuery.MESH_TOPOLOGY_SCRAPED.sql()).isEqualTo("count(istio_build{cluster_name=\"%s\"})");
    }
}

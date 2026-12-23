package com.coding.platformapi.services;

import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ClusterControlPlaneSchedulingMapperTest {
    @Test
    void clusterMapperWorksDuringRollingUpgradeAndAfterDroppingTheSwitch() throws Exception {
        var db = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String path = "mapper/k8s/K8sClusterMapper.xml";
        try (var xml = Resources.getResourceAsStream(path)) {
            new XMLMapperBuilder(xml, config, path, config.getSqlFragments()).parse();
        }
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession(true);
             var sql = session.getConnection().createStatement()) {
            sql.execute("""
                    CREATE TABLE k8s_cluster (
                        cluster_id VARCHAR PRIMARY KEY, cluster_name VARCHAR, kubeconfig VARCHAR,
                        connection_revision BIGINT DEFAULT 1, version VARCHAR, istio_version VARCHAR,
                        calico_version VARCHAR, container_runtime VARCHAR, prometheus_url VARCHAR,
                        grafana_url VARCHAR, object_storage_url VARCHAR, image_registry_host VARCHAR,
                        image_registry_project VARCHAR, description VARCHAR, ip_stack VARCHAR,
                        status VARCHAR, enabled INT, last_heartbeat_time TIMESTAMP, created_at TIMESTAMP,
                        updated_at TIMESTAMP, deleted_at TIMESTAMP, capability VARCHAR, cluster_role VARCHAR)
                    """);
            sql.execute("INSERT INTO k8s_cluster (cluster_id) VALUES ('old')");
            try (var migration = Resources.getResourceAsStream(
                    "db/migration/V2026_12_16_1__tenant_control_plane_scheduling.sql")) {
                sql.execute(new String(migration.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            try (var migration = Resources.getResourceAsStream(
                    "db/migration/V2026_12_20_2__cluster_probed_versions.sql")) {
                sql.execute(new String(migration.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            var mapper = session.getMapper(K8sClusterMapper.class);
            var cluster = new K8sCluster();
            cluster.setClusterId("new");
            cluster.setClusterRole("BUSINESS");
            mapper.insert(cluster);
            assertThat(mapper.selectByPrimaryKey("new").getClusterRole()).isEqualTo("BUSINESS");
            try (var migration = Resources.getResourceAsStream(
                    "db/migration/V2026_12_23_1__remove_tenant_control_plane_switch.sql")) {
                sql.execute(new String(migration.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
            assertThat(mapper.selectByPrimaryKey("old")).isNotNull();
            cluster.setDescription("updated");
            mapper.updateByPrimaryKeySelective(cluster);
            assertThat(mapper.selectByPrimaryKey("new").getDescription()).isEqualTo("updated");
            assertThat(mapper.selectConnectionState("new").getConnectionRevision()).isOne();
            cluster.setClusterId("custom");
            mapper.insertSelective(cluster);
            assertThat(mapper.listAll()).extracting(K8sCluster::getClusterId)
                    .containsExactlyInAnyOrder("old", "new", "custom");
            cluster.setClusterId("full");
            mapper.insert(cluster);
            assertThat(mapper.selectByPrimaryKey("full").getClusterRole()).isEqualTo("BUSINESS");
        }
    }
}

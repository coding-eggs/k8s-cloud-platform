package com.coding.platformapi.services;

import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.sql.Date;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证集群探测与连接版本变化的关系。 */
class ClusterConnectionRevisionMapperTest {
    @Test
    void normalProbeKeepsClientsWhileRotationDisableAndDeletionInvalidateThem() throws Exception {
        UnpooledDataSource db =
                new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        Configuration config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String path = "mapper/k8s/K8sClusterMapper.xml";
        try (InputStream xml = Resources.getResourceAsStream(path)) {
            new XMLMapperBuilder(xml, config, path, config.getSqlFragments()).parse();
        }
        try (SqlSession session = new SqlSessionFactoryBuilder().build(config).openSession(true);
             Statement sql = session.getConnection().createStatement()) {
            sql.execute("CREATE TABLE k8s_cluster (cluster_id VARCHAR PRIMARY KEY, enabled INT, "
                    + "kubeconfig VARCHAR, status VARCHAR, deleted_at TIMESTAMP, probed_versions VARCHAR, "
                    + "cluster_role VARCHAR, connection_revision BIGINT DEFAULT 1)");
            sql.execute("INSERT INTO k8s_cluster (cluster_id,enabled,cluster_role,kubeconfig) VALUES ('c',1,'BUSINESS','private')");
            K8sClusterMapper mapper = session.getMapper(K8sClusterMapper.class);
            K8sCluster patch = new K8sCluster();
            patch.setClusterId("c");
            patch.setStatus(K8sCluster.ClusterStatus.CONNECTED);
            mapper.updateByPrimaryKeySelective(patch);
            assertThat(mapper.selectConnectionState("c").getConnectionRevision()).isOne();

            assertThat(mapper.saveProbedVersions("c", 1, "{}")).isOne();
            assertThat(mapper.selectProbedVersions("c").getProbedVersionsJson()).isEqualTo("{}");
            assertThat(mapper.lockProbedVersions("c").getProbedVersionsJson()).isEqualTo("{}");
            assertThat(mapper.selectConnectionState("c").getConnectionRevision()).isOne();
            // 画像与连接版本必须来自同一次轻量查询，不能顺带取出管理凭据。
            K8sCluster state = mapper.selectConnectionState("c");
            assertThat(state.getClusterRole()).isEqualTo("BUSINESS");
            assertThat(state.getKubeconfig()).isNull();
            patch.setKubeconfig("rotated");
            mapper.updateByPrimaryKeySelective(patch);
            assertThat(mapper.selectConnectionState("c").getConnectionRevision()).isEqualTo(2);
            assertThat(mapper.lockProbedVersions("c").getProbedVersionsJson()).isNull();
            assertThat(mapper.saveProbedVersions("c", 1, "{}")).isZero();
            patch.setKubeconfig(null);
            patch.setEnabled(0);
            mapper.updateByPrimaryKeySelective(patch);
            K8sCluster disabled = mapper.selectConnectionState("c");
            assertThat(disabled.getConnectionRevision()).isEqualTo(3);
            assertThat(disabled.getEnabled()).isZero();
            assertThat(mapper.selectProbedVersions("c")).isNull();
            assertThat(mapper.lockProbedVersions("c")).isNull();
            assertThat(mapper.saveProbedVersions("c", 3, "{}")).isZero();
            patch.setEnabled(null);
            patch.setDeletedAt(new Date(System.currentTimeMillis()));
            mapper.updateByPrimaryKeySelective(patch);
            assertThat(mapper.selectConnectionState("c")).isNull();
            assertThat(mapper.selectProbedVersions("c")).isNull();
        }
    }
}

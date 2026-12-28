package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ManagedFieldsEntry;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证实例资源归属、状态解析与元数据清理。 */
class MiddlewareInstanceServiceTest {

    @Test
    void milvusQuotaCountIncludesEveryComponentAndEtcd() {
        // 配额预检按"主组件资源 × Pod 数"估算；Milvus 集群形态有 5 类组件 + 用户选的 etcd 副本
        MiddlewareCreateRequestDTO single = new MiddlewareCreateRequestDTO();
        single.setCode("milvus");
        single.setMode("STANDALONE");
        single.setReplicas(1);
        single.setEtcdReplicas(2);
        assertThat(MiddlewareQuota.quotaPodCount(single)).isEqualTo(3);

        MiddlewareCreateRequestDTO cluster = new MiddlewareCreateRequestDTO();
        cluster.setCode("milvus");
        cluster.setMode("CLUSTER");
        cluster.setReplicas(3);
        cluster.setEtcdReplicas(3);
        // proxy + mixCoord + dataNode + streamingNode + queryNode×3 + etcd×3
        assertThat(MiddlewareQuota.quotaPodCount(cluster)).isEqualTo(10);

        MiddlewareCreateRequestDTO defaultEtcd = new MiddlewareCreateRequestDTO();
        defaultEtcd.setCode("milvus");
        defaultEtcd.setMode("CLUSTER");
        defaultEtcd.setReplicas(1);
        assertThat(MiddlewareQuota.quotaPodCount(defaultEtcd)).isEqualTo(8);
    }

    @Test
    void stripApplyMetadataRemovesManagedFields() {
        // 真集群验证：GET 到的 CR 原样 SSA 回去会被 apiserver 拒（metadata.managedFields must be nil）
        GenericKubernetesResource live = new GenericKubernetesResource();
        ObjectMeta meta = new ObjectMeta();
        meta.setName("mw-redis-x");
        meta.setManagedFields(List.of(new ManagedFieldsEntry()));
        live.setMetadata(meta);

        MiddlewareResources.stripApplyMetadata(live);

        assertThat(live.getMetadata().getManagedFields()).isNull();
        assertThat(live.getMetadata().getName()).isEqualTo("mw-redis-x");
    }

    @Test
    void stripApplyMetadataToleratesMissingMetadata() {
        MiddlewareResources.stripApplyMetadata(new GenericKubernetesResource());
    }

    // ---------------- 资源归属（详情页「资源对象」用） ----------------

    @Test
    void workloadIsOwnedWhenNameStartsWithInstanceName() {
        // Operator 普遍用 <CR 名>-<角色> 命名（<name>-pxc / <name>-es-default / <name>-1）
        ObjectMeta meta = meta("mw-mysql-abc12345-pxc");
        assertThat(MiddlewareInstanceDetails.belongsToInstance(meta, "mw-mysql-abc12345", "mwi_1")).isTrue();
    }

    @Test
    void workloadIsOwnedWhenOwnerReferencePointsAtTheCr() {
        // ECK 的 Kibana Deployment 名字是 <name>-kb，但 ES/Kibana 的 STS/Deployment 都以 CR 为属主
        OwnerReference owner = new OwnerReferenceBuilder()
                .withKind("Kibana").withName("mw-elasticsearch-abc12345").build();
        ObjectMeta meta = meta("kibana-operator-managed");
        meta.setOwnerReferences(List.of(owner));
        assertThat(MiddlewareInstanceDetails.belongsToInstance(meta, "mw-elasticsearch-abc12345", "mwi_1")).isTrue();
    }

    @Test
    void workloadIsOwnedWhenHelmInstanceLabelMatches() {
        // chart 安装的中间件（Nacos）工作负载名不一定带实例名，但 Helm 会打 app.kubernetes.io/instance
        ObjectMeta meta = meta("nacos-server");
        meta.setLabels(Map.of("app.kubernetes.io/instance", "mw-nacos-abc12345"));
        assertThat(MiddlewareInstanceDetails.belongsToInstance(meta, "mw-nacos-abc12345", "mwi_1")).isTrue();
    }

    @Test
    void workloadIsOwnedWhenPlatformLabelMatches() {
        ObjectMeta meta = meta("something-else");
        meta.setLabels(Map.of("platform.coding/middleware-instance", "mwi_1"));
        assertThat(MiddlewareInstanceDetails.belongsToInstance(meta, "mw-redis-abc12345", "mwi_1")).isTrue();
    }

    @Test
    void unrelatedWorkloadIsNotOwned() {
        // 同一命名空间里别的实例（前缀相同但没跟着 '-'）不能算进来
        assertThat(MiddlewareInstanceDetails.belongsToInstance(
                meta("mw-redis-abc12345x"), "mw-redis-abc12345", "mwi_1")).isFalse();
        assertThat(MiddlewareInstanceDetails.belongsToInstance(
                meta("platform-middleware-redis-operator"), "mw-redis-abc12345", "mwi_1")).isFalse();
        assertThat(MiddlewareInstanceDetails.belongsToInstance(null, "mw-redis-abc12345", "mwi_1")).isFalse();
    }

    // ---------------- CR conditions ----------------

    @Test
    void conditionsAreParsedFromCrStatus() {
        GenericKubernetesResource cr = new GenericKubernetesResource();
        cr.setAdditionalProperties(Map.of("status", Map.of("conditions", List.of(
                Map.of("type", "Ready", "status", "True", "reason", "Running",
                        "message", "all good", "lastTransitionTime", "2026-10-23T10:00:00Z"),
                Map.of("type", "Initializing", "status", "False")))));

        List<MiddlewareInstanceLiveDTO.ConditionView> out = MiddlewareInstanceDetails.conditionsOf(cr);

        assertThat(out).hasSize(2);
        assertThat(out.get(0).getType()).isEqualTo("Ready");
        assertThat(out.get(0).getStatus()).isEqualTo("True");
        assertThat(out.get(0).getReason()).isEqualTo("Running");
        assertThat(out.get(1).getLastTransitionTime()).isNull();
    }

    @Test
    void conditionsAreEmptyWhenCrHasNoStatus() {
        assertThat(MiddlewareInstanceDetails.conditionsOf(new GenericKubernetesResource())).isEmpty();
    }

    private static ObjectMeta meta(String name) {
        ObjectMeta meta = new ObjectMeta();
        meta.setName(name);
        return meta;
    }

    /** R01-F11 整个 Redis 集群的预检包含主分片和每个分片的从节点。 */
    @ParameterizedTest
    @CsvSource({
            "redis,CLUSTER,3,6", "redis,SENTINEL,2,5", "redis,STANDALONE,1,1", "mysql,CLUSTER,3,6",
            "nacos,CLUSTER,3,3", "postgresql,HA,3,3", "rabbitmq,SINGLE,1,1", "elasticsearch,CLUSTER,2,2",
            "kafka,CLUSTER,3,3", "milvus,CLUSTER,2,9", "milvus,STANDALONE,1,2"
    })
    void quotaEstimateByProduct(String code, String mode, int replicas, int estimate) {
        MiddlewareCreateRequestDTO request = new MiddlewareCreateRequestDTO();
        request.setCode(code);
        request.setMode(mode);
        request.setReplicas(replicas);
        request.setReplicasPerShard(1);
        assertThat(MiddlewareQuota.quotaPodCount(request)).isEqualTo(estimate);
    }

    /** 集群最少三个分片，未指定时默认每个分片一个从节点。 */
    @ParameterizedTest
    @CsvSource({"1,,6", "4,0,4", "4,2,12"})
    void redisQuotaMatchesClusterSize(int shards, Integer followers, int expected) {
        MiddlewareCreateRequestDTO request = new MiddlewareCreateRequestDTO();
        request.setCode("redis");
        request.setMode("CLUSTER");
        request.setReplicas(shards);
        request.setReplicasPerShard(followers);
        assertThat(MiddlewareQuota.quotaPodCount(request)).isEqualTo(expected);
    }
}

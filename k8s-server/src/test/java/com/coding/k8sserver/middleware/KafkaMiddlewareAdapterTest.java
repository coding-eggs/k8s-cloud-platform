package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证 Kafka 实例配置到中间件资源定义的映射。 */
class KafkaMiddlewareAdapterTest {

    private final KafkaMiddlewareAdapter adapter = new KafkaMiddlewareAdapter();

    private MiddlewareCreateRequestDTO req(int replicas) {
        MiddlewareCreateRequestDTO r = new MiddlewareCreateRequestDTO();
        r.setInstanceId("mwi_1");
        r.setClusterId("c1");
        r.setCode("kafka");
        r.setMode("CLUSTER");
        r.setNamespace("demo");
        r.setName("mw-kafka-abc12345");
        r.setReplicas(replicas);
        r.setCpuRequest("500m");
        r.setCpuLimit("2");
        r.setMemoryRequest("1Gi");
        r.setMemoryLimit("4Gi");
        r.setStorageSize("20Gi");
        return r;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> spec(GenericKubernetesResource res) {
        return (Map<String, Object>) res.getAdditionalProperties().get("spec");
    }

    private GenericKubernetesResource byKind(List<MiddlewareAdapter.CrSpec> out, String kind) {
        return out.stream().filter(c -> kind.equals(c.resource().getKind())).findFirst().orElseThrow().resource();
    }

    @Test
    void buildsNodePoolAndKafka() {
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(req(3));

        assertThat(out).extracting(c -> c.resource().getKind()).containsExactly("KafkaNodePool", "Kafka");
        assertThat(spec(byKind(out, "KafkaNodePool")))
                .containsEntry("replicas", 3)
                .containsEntry("roles", List.of("controller", "broker"));
        assertThat(byKind(out, "Kafka").getMetadata().getAnnotations())
                .containsEntry("strimzi.io/node-pools", "enabled");
    }

    @Test
    void clusterNeedsAtLeastThreeBrokers() {
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(req(1));

        assertThat(spec(byKind(out, "KafkaNodePool"))).containsEntry("replicas", 3);
    }

    @Test
    void nodePoolCarriesStrimziClusterLabel() {
        // 真集群验证：Strimzi 按标签 strimzi.io/cluster 找 NodePool，只靠同名不算数
        //（漏了它 Kafka 永远 NotReady：No KafkaNodePools found）
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(req(3));

        assertThat(byKind(out, "KafkaNodePool").getMetadata().getLabels())
                .containsEntry("strimzi.io/cluster", "mw-kafka-abc12345")
                .containsEntry("platform.coding/managed-by", "middleware");
    }

    @Test
    void defaultKafkaVersionIsSupportedByThePinnedOperator() {
        // Strimzi 1.3.0 支持到 4.3.1；写 4.4.0 会被 operator 拒绝（UnsupportedKafkaVersionException）
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(req(3));

        assertThat((Map<String, Object>) spec(byKind(out, "Kafka")).get("kafka"))
                .containsEntry("version", "4.3.1");
    }

    @Test
    void kraftStorageUsesSharedMetadata() {
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(req(3));
        @SuppressWarnings("unchecked")
        Map<String, Object> storage = (Map<String, Object>) spec(byKind(out, "KafkaNodePool")).get("storage");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) storage.get("volumes");
        assertThat(volumes.get(0))
                .containsEntry("type", "persistent-claim")
                .containsEntry("size", "20Gi")
                .containsEntry("kraftMetadata", "shared");
    }

    @Test
    void replicationFactorsFollowBrokerCount() {
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(req(5));
        @SuppressWarnings("unchecked")
        Map<String, Object> kafka = (Map<String, Object>) spec(byKind(out, "Kafka")).get("kafka");
        @SuppressWarnings("unchecked")
        Map<String, Object> config = (Map<String, Object>) kafka.get("config");
        assertThat(config).containsEntry("default.replication.factor", 3);
        assertThat(config).containsEntry("min.insync.replicas", 2);
    }

    @Test
    void kafkaHasNoPlatformPassword() {
        assertThat(adapter.usesPlatformPassword()).isFalse();
    }

    @Test
    void statusSelectorExcludesEntityOperatorPods() {
        assertThat(adapter.statusSelector("mw-kafka-x", "Kafka"))
                .isEqualTo("strimzi.io/cluster=mw-kafka-x,strimzi.io/name=mw-kafka-x-kafka");
        assertThat(adapter.pvcSelector("mw-kafka-x", "mwi_1")).isEqualTo("strimzi.io/cluster=mw-kafka-x");
    }

    @Test
    void storageClassIsRenderedIntoVolume() {
        MiddlewareCreateRequestDTO r = req(3);
        r.setStorageClass("fast-ssd");

        @SuppressWarnings("unchecked")
        Map<String, Object> storage =
                (Map<String, Object>) spec(byKind(adapter.buildCreate(r), "KafkaNodePool")).get("storage");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> volumes = (List<Map<String, Object>>) storage.get("volumes");
        assertThat(volumes.get(0)).containsEntry("class", "fast-ssd");
    }

    // ---------------- 业务指标（Strimzi Metrics Reporter） ----------------

    @Test
    @SuppressWarnings("unchecked")
    void kafkaCrEnablesMetricsReporterWithoutConfigMap() {
        MiddlewareCreateRequestDTO r = req(3);
        r.setMetricsEnabled(true);
        Map<String, Object> kafkaCr = spec(byKind(adapter.buildCreate(r), "Kafka"));

        Map<String, Object> metricsConfig =
                (Map<String, Object>) ((Map<String, Object>) kafkaCr.get("kafka")).get("metricsConfig");
        // strimziMetricsReporter 是 Strimzi 1.3 新增：不用 ConfigMap、也不额外加边车
        assertThat(metricsConfig).containsEntry("type", "strimziMetricsReporter");
    }

    @Test
    @SuppressWarnings("unchecked")
    void metricsAreOffByDefault() {
        Map<String, Object> kafkaCr = spec(byKind(adapter.buildCreate(req(3)), "Kafka"));

        assertThat((Map<String, Object>) kafkaCr.get("kafka")).doesNotContainKey("metricsConfig");
    }

    @Test
    void metricsSpecPointsAtReporterPort() {
        MiddlewareAdapter.MetricsSpec spec = adapter.metricsSpec("mw-kafka-abc12345", "KafkaNodePool", "mwi_1");

        assertThat(spec.port()).isEqualTo(9404);
        assertThat(spec.podSelector())
                .isEqualTo("strimzi.io/cluster=mw-kafka-abc12345,strimzi.io/name=mw-kafka-abc12345-kafka");
    }

    @Test
    @SuppressWarnings("unchecked")
    void ensureMetricsAddsReporterIdempotently() {
        GenericKubernetesResource live = byKind(adapter.buildCreate(req(3)), "Kafka");
        MiddlewareScaleRequestDTO scaleReq = new MiddlewareScaleRequestDTO();
        scaleReq.setName("mw-kafka-abc12345");

        assertThat(adapter.ensureMetrics(live, KafkaMiddlewareAdapter.KAFKA, scaleReq)).isTrue();
        assertThat((Map<String, Object>) ((Map<String, Object>) spec(live).get("kafka")).get("metricsConfig"))
                .containsEntry("type", "strimziMetricsReporter");
        assertThat(adapter.ensureMetrics(live, KafkaMiddlewareAdapter.KAFKA, scaleReq)).isFalse();
    }

}

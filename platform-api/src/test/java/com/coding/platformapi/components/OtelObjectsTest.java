package com.coding.platformapi.components;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证遥测资源与网关所需权限的生成。 */
class OtelObjectsTest {

    @Test
    void itBuildsInstrumentationCollectorsAndGatewayRbac() {
        List<Map<String, Object>> objects = OtelObjects.build(true, 1, "plaintext");
        assertThat(objects).hasSize(7);
        assertThat(objects.stream()
                .map(o -> String.valueOf(((Map<?, ?>) o.get("metadata")).get("name")))
                .toList())
                .containsExactly("platform-instrumentation", "platform-instrumentation-logs",
                        "platform-instrumentation-all", "platform-otel-gateway",
                        "platform-otel-sidecar", "platform-otel-gateway-metadata",
                        "platform-otel-gateway-metadata");
    }

    @Test
    void theSidecarCollectorReadsTheSharedLogVolume() {
        String sidecar = spec(OtelObjects.build(true, 1, "plaintext"), "platform-otel-sidecar").toString();
        assertThat(sidecar).contains("mode=sidecar")
                // 采哪个文件由每个 Pod 的注解决定（downward API → env → filelog include）
                .contains("filelog").contains("${env:OTEL_FILELOG_INCLUDE}")
                .contains("metadata.annotations['platform.coding/otel-log-file']")
                .contains("platform-otel-logs")
                .contains("K8S_POD_UID")
                .contains("platform-otel-gateway-collector.monitor.svc:4317");
    }

    @Test
    void theTracingInstrumentationUsesTheHttpEndpointAndRatioPlaceholder() {
        Map<?, ?> spec = spec(OtelObjects.build(false, 1, "plaintext"), "platform-instrumentation");
        assertThat(((Map<?, ?>) spec.get("exporter")).get("endpoint"))
                .isEqualTo("http://platform-otel-gateway-collector.monitor.svc:4318");
        List<?> env = (List<?>) spec.get("env");
        assertThat(env.contains(Map.of("name", "OTEL_EXPORTER_OTLP_PROTOCOL", "value", "http/protobuf"))).isTrue();
        assertThat(env.contains(Map.of("name", "OTEL_LOGS_EXPORTER", "value", "none"))).isTrue();
        assertThat(((Map<?, ?>) spec.get("sampler")).get("argument")).isEqualTo("${otel.sampling}");
    }

    @Test
    void theLogsInstrumentationTurnsTracingOffAndAddsTheLogEnv() {
        Map<?, ?> spec = spec(OtelObjects.build(true, 1, "plaintext"), "platform-instrumentation-logs");
        assertThat(((Map<?, ?>) spec.get("sampler")).get("type")).isEqualTo("always_off");
        assertThat(spec.get("env").toString()).contains("OTEL_LOGS_EXPORTER").contains("otlp");
        assertThat(spec.get("java").toString()).contains("LOGBACK_APPENDER")
                .contains("LOG4J_APPENDER");
    }

    @Test
    void logsOffOmitsTheElasticsearchExporterAndTheLogsPipeline() {
        String off = spec(OtelObjects.build(false, 1, "plaintext"), OtelObjects.GATEWAY).toString();
        assertThat(off).doesNotContain("elasticsearch").doesNotContain("logs=");
        String on = spec(OtelObjects.build(true, 1, "plaintext"), OtelObjects.GATEWAY).toString();
        assertThat(on).contains("elasticsearch").contains("logs=")
                // 按天分割：logs_index 是前缀，日期由 logstash_format 追加（不是 Fluentd 的 %{+...}）
                .contains("logstash_format").contains("%Y.%m.%d")
                .doesNotContain("%{+yyyy.MM.dd}")
                // mapping.mode 在 0.161.0 被忽略、默认 otel（data stream）；必须用 allowed_modes 固定 none
                .contains("allowed_modes=[none]")
                .doesNotContain("mode=none");
    }

    @Test
    void theGatewayOnlyExposesTheOtlpPorts() {
        Map<?, ?> spec = spec(OtelObjects.build(true, 2, "plaintext"), OtelObjects.GATEWAY);
        assertThat(spec.get("image").toString()).endsWith("opentelemetry-collector-contrib:0.161.0");
        // 指标不走 OTel（平台指标走 Prometheus/ServiceMonitor）：没有 8889 / prometheus exporter / metrics 管道
        assertThat(spec.get("ports").toString()).contains("4317").contains("4318").doesNotContain("8889");
        assertThat(spec.toString()).doesNotContain("prometheus").doesNotContain("metrics=");
        // replicas 必须是整数：ValueTemplate 只能产出字符串，CRD 会拒
        assertThat(spec.get("replicas")).isEqualTo(2);
    }

    /** 仅追踪也用于搭配文件日志边车，不能让 SDK 默认再发一份应用日志。 */
    @ParameterizedTest
    @CsvSource({"platform-instrumentation, none, parentbased_traceidratio",
            "platform-instrumentation-logs, otlp, always_off",
            "platform-instrumentation-all, otlp, parentbased_traceidratio"})
    void instrumentationSelectsSignalsAndKeepsPodUid(String name, String exporter, String sampler) {
        Map<?, ?> spec = spec(OtelObjects.build(true, 1, "plaintext"), name);
        List<?> env = (List<?>) spec.get("env");
        assertThat(env.contains(Map.of("name", "OTEL_LOGS_EXPORTER", "value", exporter))).isTrue();
        assertThat(env.contains(Map.of("name", "OTEL_METRICS_EXPORTER", "value", "none"))).isTrue();
        assertThat(env.contains(Map.of("name", "PLATFORM_POD_UID", "valueFrom",
                Map.of("fieldRef", Map.of("fieldPath", "metadata.uid"))))).isTrue();
        assertThat(spec.get("resource")).isEqualTo(Map.of("resourceAttributes", Map.of(
                "k8s.pod.uid", "$(PLATFORM_POD_UID)", "cluster.name", "${cluster.name}")));
        assertThat(((Map<?, ?>) spec.get("sampler")).get("type")).isEqualTo(sampler);
    }

    @Test
    void theGatewayCarriesTheTempoAndEsPlaceholders() {
        String gateway = spec(OtelObjects.build(true, 1, "plaintext"), OtelObjects.GATEWAY).toString();
        assertThat(gateway).contains("${tempo.endpoint}")
                .contains("${otel.es.endpoint}")
                .contains("otel-logs")
                // 用户名/密码都从 platform-otel-es 读（来源 Secret 固定 username/password 两个 key）
                .contains("key=username").contains("key=password")
                // collector 的 env 展开用 ${env:...}（含冒号，不会命中平台占位符正则）
                .contains("${env:TEMPO_ENDPOINT}")
                .contains("${env:ES_PASSWORD}");
    }

    /** 仅按同一条规则同时匹配连接和 Pod UID，租户分配从命名空间标签取得。 */
    @Test
    void theGatewayMatchesIdentityBeforeBatchingBothSignals() {
        Map<?, ?> gateway = spec(OtelObjects.build(true, 1, "plaintext"), OtelObjects.GATEWAY);
        Map<?, ?> config = (Map<?, ?>) gateway.get("config");
        Map<?, ?> processors = (Map<?, ?>) config.get("processors");
        Map<?, ?> k8s = (Map<?, ?>) processors.get("k8sattributes");
        assertThat(k8s.get("pod_association")).isEqualTo(List.of(Map.of("sources", List.of(
                Map.of("from", "connection"), Map.of("from", "resource_attribute", "name", "k8s.pod.uid")))));
        assertThat(k8s.get("auth_type")).isEqualTo("serviceAccount");
        assertThat(k8s.get("wait_for_metadata")).isEqualTo(true);
        Map<?, ?> extract = (Map<?, ?>) k8s.get("extract");
        assertThat(extract.get("labels")).isEqualTo(List.of(Map.of("from", "namespace",
                "tag_name", "platform.allocation.id", "key", "platform.ackcp.cloud/allocation-id")));
        assertThat(OtelObjects.gatewayRbac().toString()).contains("namespaces", "platform-otel-gateway-collector")
                .doesNotContain("secrets");
        List<String> order = List.of("memory_limiter", "resource", "k8sattributes", "batch");
        Map<?, ?> service = (Map<?, ?>) config.get("service");
        assertThat(service.get("pipelines")).isEqualTo(Map.of(
                "traces", Map.of("receivers", List.of("otlp"), "processors", order,
                        "exporters", List.of("otlp/tempo")),
                "logs", Map.of("receivers", List.of("otlp"), "processors", order,
                        "exporters", List.of("elasticsearch"))));
    }

    /** 0.161.0 保留已存在的非空属性，先清理待回填名称，保留用于关联的 UID。 */
    @Test
    void clearsReportedNamesBeforeMetadataExtraction() {
        Map<?, ?> gateway = spec(OtelObjects.build(false, 1, "tls"), OtelObjects.GATEWAY);
        Map<?, ?> config = (Map<?, ?>) gateway.get("config");
        Map<?, ?> processors = (Map<?, ?>) config.get("processors");
        Map<?, ?> resource = (Map<?, ?>) processors.get("resource");
        List<?> attributes = (List<?>) resource.get("attributes");
        List<String> names = List.of("k8s.namespace.name", "k8s.pod.name", "k8s.deployment.name",
                "k8s.statefulset.name", "k8s.daemonset.name", "k8s.job.name", "k8s.node.name");
        List<Map<String, String>> expected = new ArrayList<>();
        expected.add(Map.of("key", "cluster.name", "value", "${cluster.name}", "action", "upsert"));
        expected.add(Map.of("key", "k8s.pod.ip", "action", "delete"));
        expected.add(Map.of("key", "platform.allocation.id", "action", "delete"));
        for (String name : names) {
            expected.add(Map.of("key", name, "action", "delete"));
        }
        assertThat(attributes.stream().map(Object.class::cast).toList())
                .containsExactlyInAnyOrderElementsOf(expected);
        Map<?, ?> k8s = (Map<?, ?>) processors.get("k8sattributes");
        Map<?, ?> extract = (Map<?, ?>) k8s.get("extract");
        List<String> metadata = new ArrayList<>(names);
        metadata.add("k8s.pod.uid");
        List<?> fields = (List<?>) extract.get("metadata");
        assertThat(fields.stream().map(String.class::cast).toList()).containsExactlyInAnyOrderElementsOf(metadata);
    }

    /** 明文默认为旧调用保留，单独检查 Tempo 导出器，避免命中 ES 的同名 TLS 字段。 */
    @Test
    void defaultTempoModeIsPlaintext() {
        Map<?, ?> gateway = spec(OtelObjects.build(true, 1, null), OtelObjects.GATEWAY);
        Map<?, ?> config = (Map<?, ?>) gateway.get("config");
        Map<?, ?> exporters = (Map<?, ?>) config.get("exporters");
        assertThat(exporters.get("otlp/tempo")).isEqualTo(Map.of(
                "endpoint", "${env:TEMPO_ENDPOINT}", "tls", Map.of("insecure", true)));
    }

    /** 按资源名定位，顺序只在专门的发布顺序用例中检查。 */
    private static Map<?, ?> spec(List<Map<String, Object>> objects, String name) {
        return objects.stream()
                .filter(object -> name.equals(((Map<?, ?>) object.get("metadata")).get("name")))
                .map(object -> (Map<?, ?>) object.get("spec"))
                .findFirst().orElseThrow();
    }
}

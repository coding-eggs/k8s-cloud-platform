package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.OtelObjects;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.EsConfig;
import com.coding.platformapi.models.OtelInstallRequest;
import com.coding.platformapi.models.SecretRef;
import com.coding.platformapi.services.ObjectStorageService;
import com.coding.platformapi.services.TenantService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** 用实际配方检查安装表单、历史回填与第二次发布收到的 Collector 配置。 */
class OtelInstallHandlerTest {
    private final ComponentRecipe recipe = new ComponentRecipeCatalog().recipeOf("otel-operator", "BUSINESS");
    private final K8sComponentClient client = mock();
    private final ObjectStorageService storage = mock();
    private final OtelInstallHandler handler = new OtelInstallHandler(client, storage,
            mock(TenantService.class), mock(InstallTelemetry.class), mock());

    /** 同时检查两个导出器，避免把 ES 开关误当作 Tempo 的 TLS 选项。 */
    @ParameterizedTest
    @CsvSource({
            "true,  plaintext,       false", "true,  plaintext,       true",
            "true,  tls,             false", "true,  tls,             true",
            "true,  tls-skip-verify, false", "true,  tls-skip-verify, true",
            "false, plaintext,       false", "false, plaintext,       true",
            "false, tls,             false", "false, tls,             true",
            "false, tls-skip-verify, false", "false, tls-skip-verify, true"
    })
    void gatewayHonorsIndependentTlsOptions(boolean logs, String tempoMode, boolean skipVerify) {
        OtelInstallRequest submitted = request();
        submitted.setLogsEnabled(logs);
        submitted.setTempoTlsMode(tempoMode);
        submitted.getEs().setInsecureSkipVerify(skipVerify);

        ComponentInstallHandler.Prepared prepared = prepare(submitted, Map.of());
        Map<?, ?> gateway = gateway(prepared);
        Map<?, ?> config = (Map<?, ?>) gateway.get("config");
        Map<?, ?> exporters = (Map<?, ?>) config.get("exporters");
        Map<?, ?> tempo = (Map<?, ?>) exporters.get("otlp/tempo");
        Map<?, ?> pipelines = (Map<?, ?>) ((Map<?, ?>) config.get("service")).get("pipelines");
        Object expectedTempoTls = switch (tempoMode) {
            case "plaintext" -> Map.of("insecure", true);
            case "tls-skip-verify" -> Map.of("insecure_skip_verify", true);
            default -> null;
        };
        assertThat(tempo.get("tls")).isEqualTo(expectedTempoTls);
        assertThat(pipelines.containsKey("logs")).isEqualTo(logs);
        assertThat(snapshot(prepared).getEs().isInsecureSkipVerify()).isEqualTo(skipVerify);
        if (!logs) {
            assertThat(exporters.containsKey("elasticsearch")).isFalse();
            assertThat(gateway.get("env")).isEqualTo(List.of(Map.of("name", "TEMPO_ENDPOINT",
                    "value", "tempo.monitor.svc:4317")));
            return;
        }
        Map<?, ?> es = (Map<?, ?>) exporters.get("elasticsearch");
        assertThat(es.get("tls")).isEqualTo(Map.of("insecure_skip_verify", skipVerify));
    }

    /** 只改副本数时沿用原选择。没有保存开关的旧快照延续原有自签证书配置。 */
    @ParameterizedTest
    @CsvSource({"false, false", "true, true", ", true"})
    void replaysEsFromHistory(Boolean saved, boolean expected) {
        Map<String, Object> historical = OtelValues.otelSnapshot(request());
        Map<String, Object> es = new HashMap<>();
        es.put("endpoint", "https://es:9200");
        es.put("credentialSecret", Map.of("namespace", "monitor", "name", "logs"));
        if (saved != null) {
            es.put("insecureSkipVerify", saved);
        }
        historical.put("es", es);
        OtelInstallRequest edit = new OtelInstallRequest();
        edit.setGatewayReplicas(2);

        ComponentInstallHandler.Prepared prepared = prepare(edit, historical);
        assertThat(snapshot(prepared).getEs().isInsecureSkipVerify()).isEqualTo(expected);
        Map<?, ?> config = (Map<?, ?>) gateway(prepared).get("config");
        Map<?, ?> exporters = (Map<?, ?>) config.get("exporters");
        Map<?, ?> elasticsearch = (Map<?, ?>) exporters.get("elasticsearch");
        assertThat(elasticsearch.get("tls")).isEqualTo(Map.of("insecure_skip_verify", expected));
    }

    /** Tempo 接收 gRPC 主机和端口，拒绝协议、路径、缺失主机和无效端口。 */
    @ParameterizedTest
    @ValueSource(strings = {"tempo.example", ":4317", "tempo:", "tempo:0", "tempo:65536", "tempo:abc",
            "https://tempo:4317", "tempo:4317/path", "tempo:4317?query", "tempo:4317#fragment",
            "user:private@tempo:4317", "bad host:4317", "2001:db8::1:4317", "[::1]", "999.1.1.1:4317"})
    void rejectsMalformedTempo(String endpoint) {
        OtelInstallRequest submitted = request();
        submitted.setTempoEndpoint(endpoint);

        assertThatThrownBy(() -> prepare(submitted, Map.of())).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("Tempo").hasMessageNotContaining("private");
        verifyNoInteractions(storage, client);
    }

    /** ES 使用独立 Secret。无效 URL 的异常不得回显用户信息。 */
    @ParameterizedTest
    @ValueSource(strings = {"https://", "http:///logs", "https://:9200", "http://es:", "http://es:0",
            "https://es:65536", "https://es:invalid", "https://bad host", "es:9200", "ftp://es:9200",
            "https://user:private@es:9200", "ftp://user:private@es:9200", "https://es#fragment",
            "https://es?token=private", "https://[::1]:", "https://999.1.1.1:9200"})
    void rejectsMalformedEsWhenLogging(String endpoint) {
        OtelInstallRequest submitted = request();
        submitted.getEs().setEndpoint(endpoint);

        assertThatThrownBy(() -> prepare(submitted, Map.of())).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("ES").hasMessageNotContaining("private");
        verifyNoInteractions(storage, client);
    }

    /** 合法域名、IPv4 和带方括号的 IPv6 按原文传递，ES 可使用默认端口或代理路径。 */
    @ParameterizedTest
    @CsvSource({"tempo.monitor.svc:4317, https://es.example", "127.0.0.1:1, http://127.0.0.1:9200/",
            "[2001:db8::2]:65535, https://[2001:db8::1]:9200/proxy", "localhost:4317, https://es/proxy"})
    void passesThroughValidAddressesAndEqualQuantities(String tempo, String es) {
        OtelInstallRequest submitted = request();
        submitted.setTempoEndpoint(tempo);
        submitted.getEs().setEndpoint(es);
        submitted.setGatewayCpuRequest("1000m");
        submitted.setGatewayCpuLimit("1");
        submitted.setGatewayMemoryRequest("1024Mi");
        submitted.setGatewayMemoryLimit("1Gi");

        Map<?, ?> gateway = gateway(prepare(submitted, Map.of()));
        List<?> env = (List<?>) gateway.get("env");
        assertThat(env.contains(Map.of("name", "TEMPO_ENDPOINT", "value", tempo))).isTrue();
        assertThat(env.contains(Map.of("name", "ES_ENDPOINT", "value", es))).isTrue();
        assertThat(gateway.get("resources")).isEqualTo(Map.of(
                "requests", Map.of("cpu", "1000m", "memory", "1024Mi"),
                "limits", Map.of("cpu", "1", "memory", "1Gi")));
    }

    /** 比较合并后的请求量与上限，包括新表单只覆盖一边的情形。 */
    @ParameterizedTest
    @CsvSource({"2000m, 1, 256Mi, 1Gi, CPU", "1.1, 1099m, 256Mi, 1Gi, CPU",
            "200m, 1, 2Gi, 1Gi, 内存", "200m, 1, 1Gi, 1G, 内存"})
    void checksMergedLimits(String cpuRequest, String cpuLimit, String memoryRequest, String memoryLimit,
                            String field) {
        OtelInstallRequest current = request();
        current.setGatewayCpuLimit(cpuLimit);
        current.setGatewayMemoryRequest(memoryRequest);
        OtelInstallRequest edit = new OtelInstallRequest();
        edit.setGatewayCpuRequest(cpuRequest);
        edit.setGatewayMemoryLimit(memoryLimit);

        assertThatThrownBy(() -> prepare(edit, OtelValues.otelSnapshot(current)))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining(field);
        verifyNoInteractions(storage, client);
    }

    /** 关闭日志不校验闲置的 ES 设置，不访问 Secret。重新开启时校验回填值。 */
    @Test
    void validatesSavedEsOnlyWhenLoggingIsEnabled() {
        OtelInstallRequest disabled = request();
        disabled.setLogsEnabled(false);
        disabled.setEs(new EsConfig("https://", null, false));

        ComponentInstallHandler.Prepared prepared = prepare(disabled, Map.of());
        prepared.beforeInstall(recipe.releases());
        OtelInstallRequest saved = snapshot(prepared);
        assertThat(saved.getEs().getEndpoint()).isEqualTo("https://");
        assertThat(saved.getEs().isInsecureSkipVerify()).isFalse();
        OtelInstallRequest edit = new OtelInstallRequest();
        edit.setLogsEnabled(true);
        assertThatThrownBy(() -> prepare(edit, OtelValues.otelSnapshot(saved))).hasMessageContaining("ES 地址");
        verifyNoInteractions(client, storage);
    }

    private static OtelInstallRequest request() {
        OtelInstallRequest request = new OtelInstallRequest();
        request.setLogsEnabled(true);
        request.setTempoEndpoint("tempo.monitor.svc:4317");
        request.setEs(new EsConfig("https://es:9200", new SecretRef("monitor", "logs"), true));
        return request;
    }

    private ComponentInstallHandler.Prepared prepare(OtelInstallRequest otel, Map<String, Object> previous) {
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "otel-operator", "INSTALL", null, Map.of());
        request.setOtel(otel);
        InstallHistory history = new InstallHistory(null, null, Map.of("otel", previous));
        InstallForm form = new InstallForm(request, "admin", recipe, ComponentAction.INSTALL, history, Map.of(), null);
        return handler.afterStorage(form);
    }

    /** 使用真实快照写入和回填路径，检查表单数据能否在后续升级中复用。 */
    private static OtelInstallRequest snapshot(ComponentInstallHandler.Prepared prepared) {
        Map<String, Object> platform = new HashMap<>();
        prepared.writeSnapshot(platform);
        return OtelValues.otelOf(platform.get("otel"));
    }

    /** 同名 Operator 发布两遍，仅第二遍下发七份附加资源。按资源名定位网关。 */
    private Map<?, ?> gateway(ComponentInstallHandler.Prepared prepared) {
        List<ReleaseSpec> releases = prepared.resolveValues(recipe.releases(),
                new HashMap<>(Map.of("cluster.name", "test-cluster")));
        assertThat(releases).hasSize(2);
        assertThat(releases.getFirst().contractValues()).doesNotContainKey("extraObjects");
        List<?> objects = (List<?>) releases.getLast().contractValues().get("extraObjects");
        assertThat(objects).hasSize(7);
        return objects.stream().map(item -> (Map<?, ?>) item)
                .filter(resource -> OtelObjects.GATEWAY.equals(((Map<?, ?>) resource.get("metadata")).get("name")))
                .map(resource -> (Map<?, ?>) resource.get("spec"))
                .findFirst().orElseThrow();
    }
}

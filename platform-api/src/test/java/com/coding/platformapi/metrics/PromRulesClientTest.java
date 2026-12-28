package com.coding.platformapi.metrics;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.metrics.PromRulesClient.AlertExpression;
import com.coding.platformapi.notify.AlertNotifyContextService;
import com.coding.platformapi.notify.NotifyContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** 验证多实例告警规则结果的合并及异常响应处理。 */
class PromRulesClientTest {

    private static final String BASE = "http://prom.example:9090";
    private static final Instant NOW = Instant.parse("2026-12-22T14:00:00Z");

    private MockRestServiceServer server;
    private PromRulesClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new PromRulesClient(builder.build());
    }

    private void expectSnapshot(String response) {
        server.expect(requestTo(BASE + "/api/v1/rules?type=alert")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }

    @Test
    void combines_all_instances_of_the_same_alert_and_keeps_the_oldest_evaluation() {
        expectSnapshot("""
                {"status":"success","warnings":[],"data":{"groupNextToken":"","groups":[
                  {"name":"nodes","file":"/etc/prometheus/rules/a.yaml","interval":30,"rules":[
                    {"state":"firing","name":"NodeDown","query":"up == 0","duration":30,"health":"ok",
                     "alerts":[
                       {"labels":{"alertname":"NodeDown","instance":"n1"},"annotations":{"summary":"down"},
                        "state":"firing","activeAt":"2026-12-22T13:39:00Z","value":"0e+00"},
                       {"labels":{"instance":"n2"},"state":"pending"}],
                     "evaluationTime":0.001,"lastEvaluation":"2026-12-22T13:59:30.123456789Z","type":"alerting"},
                    {"type":"alerting","name":"LowDisk","health":"ok","lastError":"","state":"inactive",
                     "lastEvaluation":"2026-12-22T13:55:00Z","alerts":[]},
                    {"type":"recording","name":"job:rate5m","health":"ok"}
                  ]},
                  {"name":"edge","rules":[
                    {"type":"alerting","name":"NodeDown","health":"ok","state":"pending",
                     "lastEvaluation":"2026-12-22T21:58:00+08:00","alerts":[
                       {"labels":{"instance":"n2","alertname":"NodeDown"},"state":"pending"},
                       {"labels":{"instance":"n3"},"state":"pending"}]}
                  ]}
                ]}}
                """);

        Map<String, PromRulesClient.AlertRuleSnapshot> snapshot = client.alertSnapshot(BASE, NOW);

        assertThat(snapshot).containsOnlyKeys("NodeDown", "LowDisk");
        assertThat(snapshot.get("NodeDown").evaluatedAt()).isEqualTo(NOW.minusSeconds(120));
        assertThat(snapshot.get("NodeDown").instances()).containsExactlyInAnyOrder(
                Map.of("alertname", "NodeDown", "instance", "n1"),
                Map.of("alertname", "NodeDown", "instance", "n2"),
                Map.of("alertname", "NodeDown", "instance", "n3"));
        assertThat(snapshot.get("LowDisk").instances()).isEmpty();
        assertThat(snapshot.get("LowDisk").evaluatedAt()).isEqualTo(NOW.minusSeconds(300));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"health\":\"err\",\"state\":\"inactive\",\"alerts\":[]",
            "\"health\":\"ok\",\"lastError\":\"timeout\",\"state\":\"inactive\",\"alerts\":[]",
            "\"state\":\"inactive\",\"alerts\":[]",
            "\"health\":\"ok\",\"alerts\":[]",
            "\"health\":\"ok\",\"state\":\"inactive\"",
            "\"health\":\"ok\",\"state\":\"firing\",\"alerts\":[]",
            "\"health\":\"ok\",\"state\":\"pending\",\"alerts\":null",
            "\"health\":\"ok\",\"state\":\"pending\",\"alerts\":[{\"state\":\"firing\",\"labels\":{}}]",
            "\"health\":\"ok\",\"state\":\"inactive\",\"alerts\":[{\"state\":\"pending\",\"labels\":{}}]",
            "\"health\":\"ok\",\"state\":\"firing\",\"alerts\":[{\"state\":\"firing\"}]",
            "\"health\":\"ok\",\"state\":\"firing\",\"alerts\":[{\"labels\":{\"instance\":\"n1\"}}]",
            "\"health\":\"ok\",\"state\":\"firing\",\"alerts\":[{\"state\":\"firing\",\"labels\":{\"instance\":1}}]",
            "\"health\":\"ok\",\"state\":\"pending\",\"alerts\":[{\"state\":\"pending\",\"labels\":{\"alertname\":\"Other\"}}]"
    })
    void a_bad_rule_excludes_all_its_namesakes_but_preserves_other_names(String fields) {
        expectSnapshot("""
                {"status":"success","data":{"groups":[
                  {"rules":[
                    {"type":"alerting","name":"A","health":"ok","state":"inactive","lastEvaluation":"%1$s","alerts":[]},
                    {"type":"alerting","name":"B","health":"ok","state":"inactive","lastEvaluation":"%1$s","alerts":[]}
                  ]},
                  {"rules":[{"type":"alerting","name":"A","lastEvaluation":"%1$s",%2$s}]}
                ]}}
                """.formatted(NOW, fields));

        assertThat(client.alertSnapshot(BASE, NOW)).containsOnlyKeys("B");
    }

    @Test
    void rejects_missing_invalid_stale_or_future_evaluations() {
        expectSnapshot("""
                {"status":"success","data":{"groups":[{"rules":[
                  {"name":"Missing","type":"alerting","health":"ok","state":"inactive","alerts":[]},
                  {"name":"Bad","type":"alerting","health":"ok","state":"inactive","alerts":[],"lastEvaluation":"bad"},
                  {"name":"Old","type":"alerting","health":"ok","state":"inactive","alerts":[],"lastEvaluation":"2026-12-22T13:54:59Z"},
                  {"name":"Future","type":"alerting","health":"ok","state":"inactive","alerts":[],"lastEvaluation":"2026-12-22T14:00:31Z"},
                  {"name":"Fresh","type":"alerting","health":"ok","state":"inactive","alerts":[],"lastEvaluation":"2026-12-22T14:00:02Z"}
                ]}]}}
                """);

        assertThat(client.alertSnapshot(BASE, NOW)).containsOnlyKeys("Fresh");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "null", "{\"status\":\"error\"}", "{\"status\":\"success\"}",
            "{\"status\":\"success\",\"data\":{\"groups\":[]}}",
            "{\"status\":\"success\",\"data\":{\"groups\":[{}]}}",
            "{\"status\":\"success\",\"data\":{\"groups\":[{\"rules\":[{\"type\":\"alerting\"}]}]}}"
    })
    void incomplete_snapshots_cannot_confirm_recovery(String response) {
        expectSnapshot(response);
        assertThatThrownBy(() -> client.alertSnapshot(BASE, NOW)).isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void rejects_partial_or_ambiguous_responses_even_with_valid_inactive_rules() {
        String response = """
                {"status":"success","data":{"groups":[{"rules":[
                  {"name":"A","type":"alerting","state":"inactive","health":"ok","alerts":[],"lastEvaluation":"%s"}
                ]}]}}
                """.formatted(NOW);
        List<String> invalid = List.of(
                response.replace("\"data\":", "\"warnings\":[\"partial result\"],\"data\":"),
                response.replace("\"groups\":", "\"groupNextToken\":\"more\",\"groups\":"),
                response.replace("\"alerts\":[]", "\"alerts\":[{}],\"alerts\":[]"));
        invalid.forEach(this::expectSnapshot);
        for (String snapshot : invalid) {
            assertThatThrownBy(() -> client.alertSnapshot(BASE, NOW))
                    .as(snapshot).isInstanceOf(CloudPlatformException.class);
        }
        server.verify();
    }

    /** 正常响应 → 解析出 groups / rules / health / state / activeAlerts。 */
    @Test
    void parses_a_normal_rules_response() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess("""
                {"status":"success","data":{"groups":[
                  {"name":"app","file":"/etc/prometheus/rules/x/monitor-app-rules-abc.yaml","rules":[
                    {"name":"HighCPU","type":"alerting","health":"ok","state":"firing",
                     "alerts":[{"labels":{}},{"labels":{}}]}
                  ]}
                ]}}
                """, MediaType.APPLICATION_JSON));

        List<PromRulesClient.RuleGroup> groups = client.groups(BASE);

        assertThat(groups).hasSize(1);
        assertThat(groups.get(0).name()).isEqualTo("app");
        assertThat(groups.get(0).file()).endsWith("monitor-app-rules-abc.yaml");
        assertThat(groups.get(0).rules()).hasSize(1);
        assertThat(groups.get(0).rules().get(0).name()).isEqualTo("HighCPU");
        assertThat(groups.get(0).rules().get(0).health()).isEqualTo("ok");
        assertThat(groups.get(0).rules().get(0).state()).isEqualTo("firing");
        assertThat(groups.get(0).rules().get(0).activeAlerts()).isEqualTo(2);
    }

    /** status != success → 抛业务异常（由调用方降级，见 Task 12）。 */
    @Test
    void a_failed_envelope_throws() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess(
                "{\"status\":\"error\",\"error\":\"bad_data: parse error\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.groups(BASE))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("parse error");
    }

    /** 畸形 JSON → 抛业务异常，不能冒泡 RuntimeException（调用方只 catch 前者会漏）。 */
    @Test
    void malformed_json_throws_a_business_exception() {
        server.expect(requestTo(BASE + "/api/v1/rules"))
                .andRespond(withSuccess("{\"status\":", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.groups(BASE)).isInstanceOf(CloudPlatformException.class);
    }

    /** 空响应体 → 抛业务异常。 */
    @Test
    void an_empty_body_throws() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess("", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.groups(BASE)).isInstanceOf(CloudPlatformException.class);
    }

    /** HTTP 500 → 抛业务异常（不是 RuntimeException）。 */
    @Test
    void an_http_error_throws_a_business_exception() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThatThrownBy(() -> client.groups(BASE)).isInstanceOf(CloudPlatformException.class);
    }

    /**
     * recording 规则没有 state / activeAlerts / alerts —— 必须容忍（不能 NPE），
     * 且归一后 state 与 activeAlerts 必须是 **null**，不能臆造成 "unknown" 或 0。
     */
    @Test
    void recording_rules_without_state_are_tolerated() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess("""
                {"status":"success","data":{"groups":[
                  {"name":"rec","file":"/x/ns-cr-abc.yaml","rules":[
                    {"name":"job:rate5m","type":"recording","health":"ok"}
                  ]}
                ]}}
                """, MediaType.APPLICATION_JSON));

        List<PromRulesClient.RuleView> rules = client.groups(BASE).get(0).rules();

        assertThat(rules.get(0).state()).isNull();
        assertThat(rules.get(0).activeAlerts()).isNull();
    }

    /**
     * recording 规则即便带了 {@code alerts: []}（某些 Prometheus 版本会），
     * {@code activeAlerts} 也必须是 null 而不是 0 —— 0 会在 UI 上显示成「没有活跃告警」，
     * 而 recording 规则根本没有告警这个概念。
     */
    @Test
    void recording_rules_never_report_active_alerts_even_with_an_empty_array() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess("""
                {"status":"success","data":{"groups":[
                  {"name":"rec","file":"/x/ns-cr-abc.yaml","rules":[
                    {"name":"job:rate5m","type":"recording","health":"ok","state":"inactive","alerts":[]}
                  ]}
                ]}}
                """, MediaType.APPLICATION_JSON));

        PromRulesClient.RuleView r = client.groups(BASE).get(0).rules().get(0);

        assertThat(r.activeAlerts()).isNull();
        assertThat(r.state()).isNull();
    }

    /** data 缺失 / groups 为 null → 空列表，不是 NPE。 */
    @Test
    void a_missing_data_section_yields_an_empty_list() {
        server.expect(requestTo(BASE + "/api/v1/rules"))
                .andRespond(withSuccess("{\"status\":\"success\"}", MediaType.APPLICATION_JSON));

        assertThat(client.groups(BASE)).isEmpty();
    }

    /** 集群级告警没有空间标签，仍可读取表达式。recording 规则不产生告警。 */
    @Test
    void alert_expressions_are_indexed_by_alertname() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess("""
                {"status":"success","data":{"groups":[
                  {"name":"app","rules":[
                    {"name":"HighCPU","type":"alerting","query":"rate(x[5m]) > 1"},
                    {"name":"job:rate5m","type":"recording","query":"rate(y[5m])"}
                  ]}
                ]}}
                """, MediaType.APPLICATION_JSON));

        List<AlertExpression> expressions = client.alertExpressions(BASE);

        assertThat(expressions).containsExactly(new AlertExpression(null, null, "HighCPU", "rate(x[5m]) > 1"));
    }

    /** 两个租户的同名告警以及同一空间的两个 CR 必须分别匹配，不能用第一条表达式覆盖整批。 */
    @Test
    void mailExpressionsRequireMatchingNamespaceAndRule() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess("""
                {"status":"success","data":{"groups":[{"rules":[
                  {"name":"CPU","type":"alerting","query":"metric_a","labels":{"namespace":"a"},
                   "annotations":{"platform_rule":"same"}},
                  {"name":"CPU","type":"alerting","query":"metric_b","labels":{"namespace":"b"},
                   "annotations":{"platform_rule":"same"}},
                  {"name":"CPU","type":"alerting","query":"metric_other","labels":{"namespace":"b"},
                   "annotations":{"platform_rule":"other"}},
                  {"name":"CPU","type":"recording","query":"not_an_alert","labels":{"namespace":"b"}}
                ]}]}}
                """, MediaType.APPLICATION_JSON));

        NotifyContext context = notificationContext(List.of(
                alert(1, "a", "same"), alert(2, "b", "same"), alert(3, "b", "other"),
                alert(4, "b", null), alert(5, "b", "gone"), alert(6, null, null)));

        assertThat(context.tenantId(1L)).isEqualTo("tenant-a");
        assertThat(context.tenantId(2L)).isEqualTo("tenant-b");
        assertThat(context.expressions()).containsExactlyInAnyOrderEntriesOf(
                Map.of(1L, "metric_a", 2L, "metric_b", 3L, "metric_other"));
        server.verify();
    }

    /** 同一个 CR 内也可能重名，缺少来源时不能猜测。集群级无空间规则仍可独立匹配。 */
    @Test
    void ambiguousOrMissingSourcesCannotSupplyAnotherScopesExpression() {
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess("""
                {"status":"success","data":{"groups":[{"rules":[
                  {"name":"CPU","type":"alerting","query":"x","labels":{"namespace":"a"},
                   "annotations":{"platform_rule":"dup"}},
                  {"name":"CPU","type":"alerting","query":"y","labels":{"namespace":"a"},
                   "annotations":{"platform_rule":"dup"}},
                  {"name":"CPU","type":"alerting","query":"cluster"}
                ]}]}}
                """, MediaType.APPLICATION_JSON));
        NotifyContext context = notificationContext(List.of(
                alert(1, "a", "dup"), alert(2, "b", null), alert(3, null, null)));
        assertThat(context.expressions()).containsExactlyEntriesOf(Map.of(3L, "cluster"));
        server.verify();
    }

    /** 有下一页或上游明确提示查询不完整时，第一条命中不能证明表达式唯一。 */
    @ParameterizedTest
    @ValueSource(strings = {"\"warnings\":[\"partial\"],\"data\":{", "\"data\":{\"groupNextToken\":\"more\","})
    void partialPrometheusReplyDoesNotProveUniqueness(String partial) {
        String payload = """
                {"status":"success",%s"groups":[{"rules":[
                 {"name":"CPU","type":"alerting","query":"partial","labels":{"namespace":"a"}}]}]}}
                """.formatted(partial);
        server.expect(requestTo(BASE + "/api/v1/rules")).andRespond(withSuccess(payload, MediaType.APPLICATION_JSON));
        NotifyContext context = notificationContext(List.of(alert(1, "a", null)));
        assertThat(context.tenantId(1L)).isEqualTo("tenant-a");
        assertThat(context.expressions()).isEmpty();
        server.verify();
    }

    private NotifyContext notificationContext(List<PlatformAlertEvent> events) {
        K8sClusterMapper clusters = mock(K8sClusterMapper.class);
        K8sCluster cluster = new K8sCluster();
        cluster.setPrometheusUrl(BASE);
        when(clusters.selectByPrimaryKey("c")).thenReturn(cluster);
        PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
        when(allocations.listActiveByCluster("c")).thenReturn(List.of(owner("a"), owner("b")));
        AlertNotifyContextService context = new AlertNotifyContextService(clusters,
                mock(PlatformTenantMapper.class), allocations, client);
        return context.build("c", events);
    }

    private static PlatformTenantNamespace owner(String namespace) {
        PlatformTenantNamespace owner = new PlatformTenantNamespace();
        owner.setNamespace(namespace);
        owner.setTenantId("tenant-" + namespace);
        owner.setCreateTime(new Date(100));
        return owner;
    }

    private static PlatformAlertEvent alert(long id, String namespace, String rule) {
        PlatformAlertEvent event = new PlatformAlertEvent();
        event.setId(id);
        event.setNamespace(namespace);
        event.setStartsAt(new Date(200));
        event.setAlertname("CPU");
        event.setAnnotations(rule == null ? "{}" : "{\"platform_rule\":\"" + rule + "\"}");
        return event;
    }
}

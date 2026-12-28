package com.coding.platformapi.metrics;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Prometheus 规则只读客户端：{@code GET <baseUrl>/api/v1/rules}。
 *
 * <p><b>只负责「拉 + 解析」，不掺业务</b> —— 怎么把这些 group 对齐到具体的 PrometheusRule
 * 由 {@code RuleRuntimeMatcher} 决定，降级成「状态未知」由调用方决定。
 * 失败一律抛 {@link CloudPlatformException}（同 {@code PromDiscoveryClient} 的口径），
 * 调用方只 catch 它就能降级，不会漏掉 RuntimeException。
 *
 * <p>⚠️ 与 {@code PromDiscoveryClient} 的一处有意偏离：那个类在自己的构造函数里 {@code new RestClient}，
 * 于是根本测不了。本类收 {@link RestClient.Builder}（生产）或已装配的 {@link RestClient}（测试），
 * 后者同 {@code CredentialProbeClient} 的既有做法。
 */
@Slf4j
@Component
public class PromRulesClient {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    /** 这个响应可能有几百 KB（全套规则），比 discovery 那几个端点重得多。 */
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final Duration MAX_EVALUATION_AGE = Duration.ofMinutes(5);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

    private final RestClient restClient;
    private final JsonMapper jsonMapper;

    /**
     * 生产构造器：自己装配 RestClient（同 {@code PromDiscoveryClient}）。
     *
     * <p>⚠️ 不注入 {@code RestClient.Builder} —— 本应用里**没有那个 bean**
     * （启动时报 {@code required a bean of type RestClient$Builder}）。保留包级私有的
     * {@link #PromRulesClient(RestClient)} 给测试用；本类有两个构造器，故必须显式 {@code @Autowired}。
     */
    @Autowired
    public PromRulesClient() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT_MS);
        factory.setReadTimeout(READ_TIMEOUT_MS);
        this.restClient = RestClient.builder().requestFactory(factory).build();
        this.jsonMapper = lenientMapper();
    }

    /** 测试专用：直接接一个已装配的 RestClient（同 {@code CredentialProbeClient} 的口径）。 */
    PromRulesClient(RestClient restClient) {
        this.restClient = restClient;
        this.jsonMapper = lenientMapper();
    }

    /** lenient：Prometheus 未知属性忽略；envelope 字段用默认命名（status/error/data/groups/rules）。 */
    private static JsonMapper lenientMapper() {
        return JsonMapper.builder()
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                // 对账使用 JSON 树，重复的 alerts 等字段不能以后一个值覆盖前一个值。
                .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .build();
    }

    /**
     * 拉取并归一。**失败时抛 {@link CloudPlatformException}**，由调用方（{@code PrometheusRuleService}）
     * 降级成「状态未知」—— 客户端只管拉，降级是业务层的事。
     */
    public List<RuleGroup> groups(String baseUrl) {
        RulesResp resp = get(URI.create(baseUrl + "/api/v1/rules"), RulesResp.class);
        if (!"success".equals(resp.status)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 查询失败: " + resp.error);
        }
        if (resp.data == null || resp.data.groups == null) {
            return List.of();
        }
        List<RuleGroup> out = new ArrayList<>(resp.data.groups.size());
        for (RulesResp.GroupJson g : resp.data.groups) {
            List<RuleView> rules = new ArrayList<>();
            if (g.rules != null) {
                for (RulesResp.RuleJson r : g.rules) {
                    // recording 规则没有 state / alerts：两者都留 null，不臆造
                    boolean alerting = "alerting".equals(r.type);
                    rules.add(new RuleView(
                            r.name,
                            r.health,
                            r.lastError,
                            alerting ? r.state : null,
                            alerting && r.alerts != null ? r.alerts.size() : null));
                }
            }
            out.add(new RuleGroup(g.name, g.file, rules));
        }
        return out;
    }

    /**
     * 一个规则组（已归一）。{@code file} 是 prometheus-operator 生成的文件路径。
     *
     * @param name 规则组名称
     * @param file 规则文件
     * @param rules 组内规则列表
     */
    public record RuleGroup(String name, String file, List<RuleView> rules) {
    }

    /**
     * 一条规则的运行状态（已归一）。{@code activeAlerts} 对 recording 规则恒为 null。
     *
     * @param name 规则名称
     * @param health 规则健康情况
     * @param lastError 最近一次评估错误
     * @param state 规则状态
     * @param activeAlerts 活跃告警
     */
    public record RuleView(String name, String health, String lastError, String state, Integer activeAlerts) {
    }

    /**
     * 同名规则最早一次评估时间，以及所有 pending / firing 实例的完整标签集合。
     *
     * @param evaluatedAt 同名规则最早的评估时间
     * @param instances 等待中或触发中的告警实例标签
     */
    public record AlertRuleSnapshot(Instant evaluatedAt, List<Map<String, String>> instances) {}

    /**
     * 仅用于核对历史告警。响应不完整时整批拒绝，单条规则不可信时跳过所有同名规则。
     * 返回值中缺少某个名字表示状态未知，只有明确返回空实例列表才表示该名字没有活动告警。
     */
    public Map<String, AlertRuleSnapshot> alertSnapshot(String baseUrl, Instant now) {
        URI uri;
        try {
            uri = URI.create(baseUrl + "/api/v1/rules?type=alert");
        } catch (IllegalArgumentException invalid) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 地址无效");
        }
        // 恢复核对和通知正文都需要完整的同名规则集合，避免把部分结果当作唯一来源。
        Map<String, List<JsonNode>> byName = completeRules(uri);
        Map<String, AlertRuleSnapshot> snapshots = new HashMap<>();
        byName.forEach((name, rules) -> {
            AlertRuleSnapshot snapshot = snapshotForName(name, rules, now);
            if (snapshot != null) {
                snapshots.put(name, snapshot);
            }
        });
        return Map.copyOf(snapshots);
    }

    /** 校验规则查询完整性。警告、分页或无法识别的同名候选都会影响调用方判断。 */
    private Map<String, List<JsonNode>> completeRules(URI uri) {
        JsonNode root = get(uri, JsonNode.class);
        if (root == null || !"success".equals(root.path("status").asString(""))
                || root.hasNonNull("error") || root.hasNonNull("errorType")) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 告警规则查询失败");
        }
        JsonNode warnings = root.path("warnings");
        JsonNode data = root.path("data");
        JsonNode groups = data.path("groups");
        // 有警告、仍有下一页或缺少规则组时，当前响应不能作为完整的告警快照。
        if ((root.has("warnings") && (!warnings.isArray() || !warnings.isEmpty()))
                || (data.has("groupNextToken") && !"".equals(data.path("groupNextToken").asString(null)))
                || !groups.isArray() || groups.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 告警规则快照不完整");
        }

        Map<String, List<JsonNode>> byName = new HashMap<>();
        for (JsonNode group : groups) {
            JsonNode rules = group.path("rules");
            if (!rules.isArray() || rules.isEmpty()) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 规则组缺少规则");
            }
            for (JsonNode rule : rules) {
                addRule(byName, rule);
            }
        }
        return byName;
    }

    private static void addRule(Map<String, List<JsonNode>> byName, JsonNode rule) {
        if ("recording".equals(rule.path("type").asString(""))) {
            return;
        }
        JsonNode name = rule.path("name");
        // 无法确定这条规则是否与其他规则同名，不能仅跳过这一条。
        if (!name.isString() || name.asString().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 告警规则缺少名称");
        }
        byName.computeIfAbsent(name.asString(), ignored -> new ArrayList<>()).add(rule);
    }

    /** 按规则名称整理当前状态快照。 */
    private static AlertRuleSnapshot snapshotForName(String name, List<JsonNode> rules, Instant now) {
        Instant oldest = null;
        Set<Map<String, String>> instances = new LinkedHashSet<>();
        for (JsonNode rule : rules) {
            if (!"alerting".equals(rule.path("type").asString(""))
                    || !"ok".equals(rule.path("health").asString(""))
                    || (rule.has("lastError") && !"".equals(rule.path("lastError").asString(null)))) {
                return null;
            }
            Instant evaluated;
            try {
                evaluated = Instant.parse(rule.path("lastEvaluation").asString(""));
            } catch (DateTimeParseException invalid) {
                // 时间格式不可识别时按缺失时间处理。
                return null;
            }
            if (evaluated.isBefore(now.minus(MAX_EVALUATION_AGE)) || evaluated.isAfter(now.plus(CLOCK_SKEW))
                    || !collectInstances(name, rule, instances)) {
                return null;
            }
            if (oldest == null || evaluated.isBefore(oldest)) {
                oldest = evaluated;
            }
        }
        return new AlertRuleSnapshot(oldest, List.copyOf(instances));
    }

    /** 收集规则对应的实例状态。 */
    private static boolean collectInstances(String name, JsonNode rule, Set<Map<String, String>> instances) {
        JsonNode alerts = rule.path("alerts");
        if (!alerts.isArray()) {
            return false;
        }
        // 同一规则可以同时有 pending 和 firing 实例，规则状态取其中最高级。
        String state = "inactive";
        for (JsonNode alert : alerts) {
            String instanceState = alert.path("state").asString("");
            if (!"pending".equals(instanceState) && !"firing".equals(instanceState)) {
                return false;
            }
            if (!"firing".equals(state)) {
                state = instanceState;
            }
            JsonNode labels = alert.path("labels");
            if (!labels.isObject()) {
                return false;
            }
            Map<String, String> identity = new HashMap<>();
            for (Map.Entry<String, JsonNode> label : labels.properties()) {
                if (label.getKey().isBlank() || !label.getValue().isString()) {
                    return false;
                }
                identity.put(label.getKey(), label.getValue().asString());
            }
            identity.putIfAbsent("alertname", name);
            if (!name.equals(identity.get("alertname"))) {
                return false;
            }
            instances.add(Map.copyOf(identity));
        }
        return state.equals(rule.path("state").asString(""));
    }

    /**
     * 保留来源信息，调用方可区分同一集群中同名的告警。
     *
     * @param namespace 告警规则的 namespace 标签，集群级规则可以为空
     * @param ruleName 平台写入的 platform_rule 注解，非平台规则可以为空
     * @param alertName Prometheus 告警名称
     * @param query 该规则的 PromQL 表达式
     */
    public record AlertExpression(String namespace, String ruleName, String alertName, String query) {}

    /**
     * 一次读取通知使用的所有告警表达式，保留重名项供投递时判定歧义。
     *
     * @param baseUrl 当前集群的 Prometheus 地址
     * @return 告警规则及其来源，不包含 recording 规则
     * @throws CloudPlatformException 查询或解析失败
     */
    public List<AlertExpression> alertExpressions(String baseUrl) {
        // 同名项要保留至业务层按空间和 CR 过滤，缺少标签时不能猜测文件名前缀。
        Map<String, List<JsonNode>> byName = completeRules(URI.create(baseUrl + "/api/v1/rules"));
        List<AlertExpression> out = new ArrayList<>();
        for (List<JsonNode> rules : byName.values()) {
            for (JsonNode rule : rules) {
                out.add(expressionOf(rule));
            }
        }
        return out;
    }

    private static AlertExpression expressionOf(JsonNode rule) {
        if (!"alerting".equals(rule.path("type").asString(""))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 告警规则类型无效");
        }
        String namespace = rule.path("labels").path("namespace").asString(null);
        String ruleName = rule.path("annotations").path("platform_rule").asString(null);
        return new AlertExpression(namespace, ruleName, rule.path("name").asString(), rule.path("query").asString(null));
    }

    /** GET + 反序列化 Prometheus 标准 envelope（{status,data,error}）。HTTP/解析异常统一转业务异常。 */
    private <T> T get(URI uri, Class<T> type) {
        String body;
        try {
            body = restClient.get().uri(uri).retrieve().body(String.class);
        } catch (Exception e) {
            // 上游异常可能包含完整 URL 和响应正文，日志只记录请求阶段与异常类型。
            log.error("Prometheus 规则请求失败，异常类型={}", e.getClass().getSimpleName());
            throw new CloudPlatformException(EnumResponseType.ERROR, "查询 Prometheus 失败");
        }
        if (body == null || body.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 返回空响应");
        }
        try {
            return jsonMapper.readValue(body, type);
        } catch (Exception e) {
            log.error("解析 Prometheus 规则响应失败，异常类型={}", e.getClass().getSimpleName());
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 响应解析失败");
        }
    }

    /** /api/v1/rules 响应（只取 data.groups[]）。 */
    @Data
    public static class RulesResp {
        private String status;
        private String error;
        private RulesData data;

        /** 规则查询响应中的分组列表。 */
        @Data
        public static class RulesData {
            private List<GroupJson> groups;
        }

        /** 监控规则查询响应中的规则组。 */
        @Data
        public static class GroupJson {
            private String name;
            /** prometheus-operator 的文件路径，形如 …/rulefiles-0/<ns>-<CR名>-<uuid>.yaml */
            private String file;
            private List<RuleJson> rules;
        }

        /** 规则组内单条规则的原始响应。 */
        @Data
        public static class RuleJson {
            private String name;
            private String type;            // alerting | recording
            private String health;          // ok | err | unknown
            private String lastError;
            private String state;           // inactive | pending | firing（recording 无）
            /** PromQL 表达式（通知正文用；runtime 匹配不用它） */
            private String query;
            private List<Object> alerts;    // 只取长度
        }
    }

}

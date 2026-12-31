package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.alert.AlertDeliveryMapper;
import com.coding.data.mapper.alert.NotificationChannelMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.models.alert.AlertDelivery;
import com.coding.data.models.alert.NotificationChannel;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.AlertSource;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.data.models.k8s.PlatformAlertEventQuery;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.models.AlertQueryRequest;
import com.coding.platformapi.notify.AlertNotifyContextService;
import com.coding.platformapi.notify.DeliveryMessages;
import com.coding.platformapi.notify.NotifyContext;
import com.coding.platformapi.models.AlertWebhookRequest;
import com.coding.common.security.AuthContext;
import org.springframework.beans.factory.annotation.Autowired;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 告警列表。
 *
 * <p>列表和处理操作均按当前身份传入租户 ID，由查询在分页或加锁前核对告警对应的分配。
 * 只有平台视图可以查看尚未分配的空间和历史分配的告警。
 */
@Slf4j
@Service
public class AlertService {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    /** 固定值：自检造的告警用这个 alertname，便于筛出来与清理。 */
    static final String SELF_TEST_ALERTNAME = "PlatformSelfTest";

    private final PlatformAlertEventMapper mapper;
    private final PlatformTenantNamespaceMapper allocs;
    private final AuthContext authContext;
    /** 反查告警来源（读 PrometheusRule 对象）—— 与投递引擎共用同一实现 */
    private final RuleSourceResolver ruleSourceResolver;
    /** labels.platform_notify（渠道 code）→ 显示名 */
    private final NotificationChannelMapper channels;
    /** 列表回填「最新一次投递状态」 */
    private final AlertDeliveryMapper deliveries;
    /** 列表回填「哪个集群 / 哪个租户」（与通知正文同一份口径） */
    private final AlertNotifyContextService notifyContext;
    private final JsonMapper json = JsonMapper.builder().build();

    /** 自检用的回环客户端工厂（每次调用新建一个，避免把连接状态带进长活 bean）。 */
    private final RestClient.Builder restClientBuilder;

    private final String webhookToken;
    /** 自己的回环基址：http://127.0.0.1:{server.port}{context-path} */
    private final String selfBaseUrl;

    /**
     * 生产构造器。
     *
     * <p>⚠️ 不注入 {@link RestClient.Builder} —— 本应用里没有那个 bean（同 {@code PromRulesClient} 的坑）。
     * 本类有两个构造器，故显式 {@code @Autowired}。
     */
    @Autowired
    public AlertService(PlatformAlertEventMapper mapper,
                        PlatformTenantNamespaceMapper allocs,
                        AuthContext authContext,
                        RuleSourceResolver ruleSourceResolver,
                        NotificationChannelMapper channels,
                        AlertDeliveryMapper deliveries,
                        AlertNotifyContextService notifyContext,
                        @Value("${platform.alert.webhook.token}") String webhookToken,
                        @Value("${server.port}") int serverPort,
                        @Value("${server.servlet.context-path:}") String contextPath) {
        this(mapper, allocs, authContext, ruleSourceResolver, channels, deliveries, notifyContext,
                RestClient.builder(), webhookToken, "http://127.0.0.1:" + serverPort + contextPath);
    }

    /** 测试专用：传入已 bind 了 {@code MockRestServiceServer} 的 builder。 */
    AlertService(PlatformAlertEventMapper mapper,
                 PlatformTenantNamespaceMapper allocs,
                 AuthContext authContext,
                 RuleSourceResolver ruleSourceResolver,
                 NotificationChannelMapper channels,
                 AlertDeliveryMapper deliveries,
                 AlertNotifyContextService notifyContext,
                 RestClient.Builder restClientBuilder,
                 String webhookToken,
                 String selfBaseUrl) {
        this.mapper = mapper;
        this.allocs = allocs;
        this.authContext = authContext;
        this.ruleSourceResolver = ruleSourceResolver;
        this.channels = channels;
        this.deliveries = deliveries;
        this.notifyContext = notifyContext;
        this.restClientBuilder = restClientBuilder;
        this.webhookToken = webhookToken;
        this.selfBaseUrl = selfBaseUrl;
    }

    private String alertTenant(TokenUserInfo actor) {
        // 已带租户信息时必须有有效 ID，不能因字段空白退回平台视图。
        if (actor != null && actor.getTenantInfo() != null) {
            String tenantId = actor.getTenantInfo().getTenantId();
            if (StringUtils.hasText(tenantId)) {
                return tenantId;
            }
        } else if (actor != null && authContext.isPlatformSide()) {
            return null;
        }
        throw new IllegalArgumentException("请先选择有权访问的租户或平台视图");
    }

    /** 取得当前处理人并锁定告警事件，再登记处理结果。 */
    @Transactional
    public List<PlatformAlertEventMapper.HandlingEntry> handling(long id, String action, String note) {
        TokenUserInfo actor = authContext.current();
        // 将调用者可访问的租户作为锁定条件，避免越权读取或同时认领同一事件。
        if (mapper.lockEvent(id, alertTenant(actor)) == null) {
            throw new IllegalArgumentException("没有可访问的告警记录");
        }
        // 在锁内读取处理历史，后续认领检查和写入共用同一事务。
        List<PlatformAlertEventMapper.HandlingEntry> entries = mapper.handling(id);
        if (action == null) {
            return entries;
        }
        if ("CLAIM".equals(action)) {
            Optional<PlatformAlertEventMapper.HandlingEntry> owner =
                    entries.stream().filter(e -> "CLAIM".equals(e.kind())).findFirst();
            // 同一处理人重复认领时直接返回锁内读到的历史，不追加记录。
            if (owner.isPresent() && owner.get().actor().equals(actor.getUsername())) {
                return entries;
            }
            if (owner.isPresent()) {
                throw new IllegalArgumentException("告警已由 " + owner.get().actor() + " 认领");
            }
            note = null;
        } else if (!"NOTE".equals(action) || note == null || note.isBlank() || note.length() > 1000) {
            throw new IllegalArgumentException("处理备注需为 1 至 1000 字");
        }
        mapper.addHandling(id, actor.getUsername(), action, note);
        return mapper.handling(id);
    }

    /** 告警列表（租户身份自动收窄到本租户命名空间）。 */
    public List<PlatformAlertEvent> list(AlertQueryRequest req) {
        PlatformAlertEventQuery q = new PlatformAlertEventQuery();
        q.setClusterId(req.getClusterId());
        q.setFrom(req.getFrom());
        q.setTo(req.getTo());
        q.setNamespace(req.getNamespace());
        q.setStatus(req.getStatus());
        q.setSeverity(req.getSeverity());
        q.setAlertname(req.getAlertname());
        q.setExcludeWatchdog(!Boolean.TRUE.equals(req.getShowWatchdog()));   // 默认排除
        q.setCursorStartsAt(req.getCursorStartsAt());
        q.setCursorId(req.getCursorId());
        q.setLimit(clamp(req.getLimit()));

        // 从认证上下文确定查询范围，只有有效的平台身份可以不限定租户。
        String tokenTenantId = alertTenant(authContext.current());
        q.setTenantId(tokenTenantId);
        // 使用已限定的租户条件和分页游标查询本页事件。
        List<PlatformAlertEvent> rows = mapper.query(q);
        // 按当前租户范围反查来源规则和分组，反查失败时保留告警列表。
        attachSources(rows, req.getClusterId(), tokenTenantId);
        // 将通知标签中的渠道编码转换为显示名，渠道已删除时保留原编码。
        attachNotifyChannel(rows);
        // 批量读取投递记录，每个事件只展示最近一次结果。
        attachDelivery(rows);
        // 回填集群和租户名称，与通知正文使用同一套归属信息。
        attachOwnership(rows, req.getClusterId());
        return rows;
    }

    /**
     * 回填「哪个集群 / 哪个租户」—— 告警详情页要回答「这是谁的、在哪」。
     * 与通知正文共用 {@link AlertNotifyContextService} 的口径，避免两边各写一套。
     */
    private void attachOwnership(List<PlatformAlertEvent> rows, String clusterId) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        NotifyContext ctx = notifyContext.ownership(clusterId, rows);
        for (PlatformAlertEvent row : rows) {
            row.setClusterName(ctx.clusterName());
            row.setTenantName(ctx.tenantName(row.getId()));
        }
    }

    /**
     * 回填「最新一次投递状态」。一次批量查询（按 id desc），每个 event 取第一条 ——
     * 比按行查省掉 N 次往返。
     */
    private void attachDelivery(List<PlatformAlertEvent> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<Long> ids = rows.stream().map(PlatformAlertEvent::getId)
                .filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        Map<Long, AlertDelivery> latest = new HashMap<>();
        for (AlertDelivery d : deliveries.selectLatestByEventIds(ids)) {
            latest.putIfAbsent(d.getEventId(), d);
        }
        for (PlatformAlertEvent row : rows) {
            AlertDelivery d = latest.get(row.getId());
            if (d != null) {
                row.setDeliveryStatus(d.getStatus());
                // 历史记录可能保存过完整的 SMTP 响应，列表和详情只展示固定的业务提示。
                row.setDeliveryError(DeliveryMessages.forDisplay(d.getStatus(), d.getLastError()));
            }
        }
    }

    /**
     * 回填「这条告警用什么通知方式」：{@code labels.platform_notify} 里只有渠道 code
     * （label 值 ≤63 且不能放用户列表），这里翻成显示名。
     *
     * <p>查不到渠道时回填 code 本身 —— 让「渠道被删了」在列表上看得见。
     */
    private void attachNotifyChannel(List<PlatformAlertEvent> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        for (PlatformAlertEvent row : rows) {
            String code = labelValue(row.getLabels(), "platform_notify");
            if (!StringUtils.hasText(code)) {
                continue;
            }
            NotificationChannel c = channels.selectByCode(code);
            row.setNotifyChannelName(c == null ? code : c.getName());
        }
    }

    /** 从 labels 的 JSON 串里取一个键；空串/坏 JSON 一律返回 null。 */
    private String labelValue(String labelsJson, String key) {
        if (!StringUtils.hasText(labelsJson)) {
            return null;
        }
        try {
            Map<String, String> labels = json.readValue(labelsJson,
                    new TypeReference<LinkedHashMap<String, String>>() {
                    });
            return labels == null ? null : labels.get(key);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 反查「这条告警是哪个 PrometheusRule 的哪个组定义的」—— 实现见 {@link RuleSourceResolver}。
     *
     * <p>反查失败/规则已改名删除都降级为空来源 —— 列表是主功能，不能因为反查挂了就 500。
     */
    private void attachSources(List<PlatformAlertEvent> rows, String clusterId, String tokenTenantId) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Map<String, List<AlertSource>> index = ruleSourceResolver.resolve(clusterId, tokenTenantId, rows);
        if (index == null) {
            return;                       // 没做成反查：来源留 null（前端与「查了但没有」区分开）
        }
        for (PlatformAlertEvent row : rows) {
            List<AlertSource> hits = index.get(RuleSourceResolver.key(row.getNamespace(), row.getAlertname()));
            row.setSources(hits == null ? List.of() : hits);
        }
    }

    private static int clamp(Integer limit) {
        if (limit == null || limit <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(limit, MAX_LIMIT);
    }

    /**
     * 自检：往**自己的回环地址**投一条合成告警（firing + resolved），走完整的
     * HTTP → 放行 → 密钥校验 → 解析 → 落库链路。
     *
     * <p>为什么要它：集群侧配好 Alertmanager 之前，验收「链路通不通」只能等真告警。
     * 这个端点让平台能自证 —— 而且它验的是**平台这一侧**的全部环节，与集群那一侧正交。
     *
     * <p>⚠️ 刻意打**回环地址**（127.0.0.1:server.port + context-path）而不是直接调 ingest service：
     * 后者会把 HTTP 层、放行、密钥校验、body 解析全部绕过 —— 而那几层恰恰是最容易配错的。
     */
    public SelfTestResult selfTest(String clusterId) {
        String url = selfBaseUrl + "/alert/webhook?clusterId=" + clusterId;
        // 发**真实信封**（与 Alertmanager 推的形状一致），这样自检才验得到真实解析路径
        AlertWebhookRequest payload = new AlertWebhookRequest();
        payload.setVersion("4");
        payload.setStatus("firing");
        payload.setReceiver("platform-self-test");
        payload.setAlerts(buildSelfTestAlerts(clusterId));
        String authorization = webhookToken.startsWith("Bearer ") ? webhookToken : "Bearer " + webhookToken;
        int status;
        try {
            status = restClientBuilder.build().post().uri(url)
                    .header("Authorization", authorization)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .exchange((req, res) -> res.getStatusCode().value());
        } catch (Exception e) {
            // 仅传输异常走 -1 分支，已收到的 4xx/5xx 仍返回真实状态并查询接收记录。
            log.warn("告警自检回环请求失败", FailureDiagnostics.diagnostic(e));
            return new SelfTestResult(-1, 0, List.of(), loopbackFailure(e));
        }
        List<Long> ids = mapper.findIdsByAlertname(clusterId, SELF_TEST_ALERTNAME);
        if (ids == null) {
            ids = List.of();
        }
        return new SelfTestResult(status, ids.size(), ids, null);
    }

    /** RestClient 会包装连接异常，只按异常类型区分原因，避免返回带地址的请求文本。 */
    private static String loopbackFailure(Exception failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        if (cause instanceof SocketTimeoutException || cause instanceof HttpTimeoutException) {
            return "告警回环请求超时，请检查服务状态";
        }
        if (cause instanceof ConnectException) {
            return "无法连接告警接收服务";
        }
        return "告警回环请求失败，请检查服务连通性";
    }

    /** 物理删。幂等 —— 已经没了也返回成功（清测试数据时连着点两下不该报错）。 */
    public void delete(long id) {
        mapper.deleteById(id);
    }

    /**
     * 自检结果：三个数字定位链路断在哪一层。
     *
     * @param status 自检状态
     * @param rowCount 记录数量
     * @param ids 相关记录标识
     * @param error 自检错误信息
     */
    @Schema(description = "告警链路自检的状态与相关记录")
    public record SelfTestResult(
            @Schema(description = "自检状态") int status,
            @Schema(description = "记录数量") int rowCount,
            @Schema(description = "相关记录标识") List<Long> ids,
            @Schema(description = "自检错误信息") String error) {}

    /**
     * 造两条自检告警：**resolved 在前、firing 在后**，startsAt 相差 1 秒 ——
     * 同一个 fingerprint 的两个会话，正好把幂等键的另一半也验了。
     * <p>{@code labels.namespace} 取该集群任一真实分配；一个都没有就留空（空 namespace 也要能落库）。
     */
    private List<AlertWebhookRequest.Alert> buildSelfTestAlerts(String clusterId) {
        String namespace = firstAllocatedNamespace(clusterId);
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        List<AlertWebhookRequest.Alert> out = new ArrayList<>();
        out.add(selfTestAlert("resolved", namespace, now, now.plus(1, ChronoUnit.MINUTES)));
        out.add(selfTestAlert("firing", namespace, now.plus(1, ChronoUnit.SECONDS), null));
        return out;
    }

    private String firstAllocatedNamespace(String clusterId) {
        try {
            List<PlatformTenantNamespace> rows = allocs.listByCluster(clusterId);
            // 自检沿用分配列表中首个非空名称，不重排候选空间。
            return rows == null ? null : rows.stream().map(PlatformTenantNamespace::getNamespace)
                    .filter(StringUtils::hasText).findFirst().orElse(null);
        } catch (Exception e) {
            // 自检可以不带命名空间，保留反查故障的诊断，避免记录 SQL 或回调凭据。
            log.warn("告警自检未能读取命名空间分配，继续执行无命名空间自检，异常类型 {}",
                    e.getClass().getSimpleName());
        }
        return null;
    }

    private static AlertWebhookRequest.Alert selfTestAlert(String state, String namespace,
                                                           Instant startsAt, Instant endsAt) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("alertname", SELF_TEST_ALERTNAME);
        labels.put("severity", "info");
        if (StringUtils.hasText(namespace)) {
            labels.put("namespace", namespace);
        }

        AlertWebhookRequest.Alert a = new AlertWebhookRequest.Alert();
        a.setStatus(state);          // 字符串（webhook 契约），不是对象
        a.setLabels(labels);
        a.setAnnotations(Map.of("summary", "平台告警链路自检"));
        a.setStartsAt(startsAt.toString());
        if (endsAt != null) {
            a.setEndsAt(endsAt.toString());
        }
        a.setFingerprint("platform-self-test");
        return a;
    }
}

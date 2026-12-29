package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.configs.AlertWebhookTokenCheck;
import com.coding.platformapi.models.AlertWebhookRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

/** 校验 Alertmanager 推送，按入库结果分发告警并决定是否需要重试。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlertWebhookService {

    private static final int MAX_CLUSTER_ID_LENGTH = 64;

    private final AlertWebhookTokenCheck tokenCheck;
    private final AlertIngestService ingest;
    private final AlertDispatchService dispatch;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    /** 告警批次的处理结果，由入口映射为 Alertmanager 使用的 HTTP 状态码。 */
    public enum Outcome {
        /** 共享密钥缺失或不匹配。 */
        UNAUTHORIZED,
        /** 集群标识为空或超长。 */
        INVALID_CLUSTER,
        /** 整批请求体无法解析。 */
        INVALID_BODY,
        /** 入库或回查失败，需要重试。 */
        RETRY,
        /** 批次处理完成，允许没有可分发的告警。 */
        ACCEPTED
    }

    /**
     * 告警批次处理回执。
     *
     * @param outcome 批次的处理结果
     * @param accepted 入库服务返回的会话数，部分失败时只计已成功的会话
     */
    public record Receipt(Outcome outcome, int accepted) {}

    /**
     * 先校验共享密钥和集群标识，再解析、保存和分发告警。
     *
     * @param authorization 原始授权头，允许携带 Bearer 前缀
     * @param clusterId 接收地址中指定的目标集群
     * @param rawBody Alertmanager 信封或兼容旧版自检的裸数组
     * @return 处理结果及已接收的会话数
     */
    public Receipt receive(String authorization, String clusterId, String rawBody) {
        if (!tokenCheck.matches(authorization)) {
            log.warn("告警接收端点鉴权失败（Authorization {}）",
                    authorization == null ? "缺失" : "不匹配");
            return new Receipt(Outcome.UNAUTHORIZED, 0);
        }
        if (!StringUtils.hasText(clusterId) || clusterId.length() > MAX_CLUSTER_ID_LENGTH) {
            log.warn("告警推送缺少 clusterId 查询参数或超长。");
            return new Receipt(Outcome.INVALID_CLUSTER, 0);
        }

        List<AlertWebhookRequest.Alert> alerts;
        try {
            alerts = parseAlerts(rawBody);
        } catch (Exception e) {
            // 告警标签和注解可能包含敏感值，避免记录请求体或带原文的解析异常。
            log.warn("告警推送的请求体解析失败，原因类型={}", e.getClass().getSimpleName());
            return new Receipt(Outcome.INVALID_BODY, 0);
        }

        List<PlatformAlertEvent> stored;
        Outcome outcome = Outcome.ACCEPTED;
        try {
            stored = ingest.ingest(clusterId, alerts);
        } catch (AlertIngestService.IngestFailure e) {
            // 已落库的会话照常投递，重试时由事件和投递的唯一键去重。
            stored = e.stored();
            outcome = Outcome.RETRY;
        } catch (Exception e) {
            log.error("告警落库整体失败（cluster={}）", clusterId, FailureDiagnostics.diagnostic(e));
            return new Receipt(Outcome.RETRY, 0);
        }

        // 异步投递提交失败不能改变入库结果，否则会引发整批告警的额外重推。
        if (!stored.isEmpty()) {
            try {
                dispatch.dispatch(clusterId, stored);
            } catch (Exception e) {
                log.error("触发告警投递失败（cluster={}）", clusterId, FailureDiagnostics.diagnostic(e));
            }
        }
        return new Receipt(outcome, stored.size());
    }

    /** 真实推送使用信封，旧版自检和手工调用也可以直接传数组。 */
    private List<AlertWebhookRequest.Alert> parseAlerts(String rawBody) {
        JsonNode root = jsonMapper.readTree(rawBody == null ? "" : rawBody);
        if (root == null || !(root.isArray() || root.isObject())) {
            throw new IllegalArgumentException("告警推送需提供信封或数组");
        }
        JsonNode items = root.isArray() ? root : root.get("alerts");
        if (items == null || items.isNull()) {
            return List.of();
        }
        if (!items.isArray()) {
            throw new IllegalArgumentException("alerts 必须是数组");
        }
        // 单条字段类型错误不应连累同一批合法的触发或恢复通知。
        List<AlertWebhookRequest.Alert> alerts = new ArrayList<>();
        for (JsonNode item : items) {
            if (!item.isObject()) {
                continue;
            }
            try {
                alerts.add(jsonMapper.treeToValue(item, AlertWebhookRequest.Alert.class));
            } catch (JacksonException malformed) {
                log.warn("跳过无法解析的单条告警");
            }
        }
        return alerts;
    }
}

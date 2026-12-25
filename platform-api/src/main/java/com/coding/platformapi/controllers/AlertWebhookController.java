package com.coding.platformapi.controllers;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.configs.AlertWebhookTokenCheck;
import com.coding.platformapi.models.AlertWebhookRequest;
import com.coding.platformapi.services.AlertDispatchService;
import com.coding.platformapi.services.AlertIngestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Alertmanager 的告警推送入口。
 *
 * <h2>⚠️ 为什么这个控制器不走本仓的常规异常路线</h2>
 * 本仓的 {@code GlobalExceptionHandler} 对 {@code CloudPlatformException} 一律回 **HTTP 200**
 * 加 body 里的错误码 —— 其余端点都这么用，前端按 code 判断。**但 Alertmanager 只看状态码**：
 * 它收到 2xx 就认为投递成功，不会重试、不会有任何异常痕迹。密钥错了回 200 = **告警被静默丢掉**。
 *
 * <p>所以本类**直接返回 {@link ResponseEntity}**，并且把请求体收成 {@code String} 自己解析
 * （否则畸形 JSON 会被全局处理器的 {@code HttpMessageNotReadableException} 分支当成 200 吞掉）。
 * 三种失败模式的状态码全部由本类说了算：
 *
 * <ul>
 *   <li>密钥不对 → <b>401</b></li>
 *   <li>体解析失败 / clusterId 缺失 → <b>400</b></li>
 *   <li>落库或回查异常 → <b>503</b>，已成功的会话照常投递，重试按唯一键去重</li>
 * </ul>
 *
 * <p>{@code clusterId} 走 <b>URL 查询参数</b>（Alertmanager 的 receiver url 里带
 * {@code ?clusterId=xxx}）：平台纳管多集群，写死在配置里就不对了；一个集群配一个 receiver
 * 本来就该分得清。缺失回 400 —— 配错了要能看出来，不能默默归到某个默认集群。
 */
@Slf4j
@Tag(name = "告警", description = "Alertmanager webhook 接收")
@RestController
@RequestMapping("/alert")
@RequiredArgsConstructor
public class AlertWebhookController {

    private final AlertIngestService ingest;
    private final AlertWebhookTokenCheck tokenCheck;
    private final AlertDispatchService dispatch;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    /**
     * 接收 Alertmanager 的告警推送（共享密钥鉴权；真实状态码）。
     *
     * @param authorization 请求携带的授权信息
     * @param clusterId 目标集群标识
     * @param rawBody 原始请求体
     */
    @PostMapping("/webhook")
    @Operation(summary = "接收 Alertmanager 的告警推送（共享密钥鉴权；真实状态码）")
    public ResponseEntity<ResponseData<Map<String, Integer>>> webhook(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(required = false) String clusterId,
            @RequestBody(required = false) String rawBody) {

        if (!tokenCheck.matches(authorization)) {
            log.warn("告警接收端点鉴权失败（Authorization {}）",
                    authorization == null ? "缺失" : "不匹配");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ResponseData<>(EnumResponseType.ALERT_WEBHOOK_UNAUTHORIZED.getCode(),
                            "告警接收端点鉴权失败。", null));
        }
        if (!StringUtils.hasText(clusterId) || clusterId.length() > 64) {
            log.warn("告警推送缺少 clusterId 查询参数或超长。");
            return ResponseEntity.badRequest()
                    .body(new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL.getCode(),
                            "请在 receiver 的 URL 中提供有效的 clusterId 查询参数。", null));
        }

        List<AlertWebhookRequest.Alert> alerts;
        try {
            alerts = parseAlerts(rawBody);
        } catch (Exception e) {
            log.warn("告警推送的请求体解析失败（前 500 字符）：{}",
                    rawBody == null ? "null" : rawBody.substring(0, Math.min(500, rawBody.length())), e);
            return ResponseEntity.badRequest()
                    .body(new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL.getCode(),
                            "请求体不是 Alertmanager 的 webhook 信封（{version,status,alerts:[...]}）。", null));
        }

        List<PlatformAlertEvent> stored;
        boolean retry = false;
        try {
            stored = ingest.ingest(clusterId, alerts);
        } catch (AlertIngestService.IngestFailure e) {
            // 部分落库失败时仍分发已保存的事件，最终返回 503 和已接收数量。
            stored = e.stored();
            retry = true;
        } catch (Exception e) {
            log.error("告警落库整体失败（cluster={}）", clusterId, e);
            stored = List.of();
            retry = true;
        }

        // 投递是异步的（@Async）；而且这里再包一层 try —— 邮件发不出去绝不能让 webhook 变成 500，
        // 那会让 Alertmanager 以为投递失败而反复重推同一条告警。
        if (!stored.isEmpty()) {
            try {
                dispatch.dispatch(clusterId, stored);
            } catch (Exception e) {
                log.error("触发告警投递失败（cluster={}）", clusterId, e);
            }
        }
        Map<String, Integer> result = Map.of("accepted", stored.size());
        if (retry) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ResponseData<>(EnumResponseType.ERROR.getCode(), "告警落库失败，请重试。", result));
        }
        return ResponseEntity.ok(new ResponseData<>(result));
    }

    /**
     * 解析请求体。
     *
     * <p>**正常路径是信封对象**（Alertmanager webhook 契约）；裸数组只在一种情况下出现：
     * 平台自己的自检（早期版本）或手工 curl。两者都收，但不要因此把信封当成可选 ——
     * 真实推送永远是信封。
     */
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

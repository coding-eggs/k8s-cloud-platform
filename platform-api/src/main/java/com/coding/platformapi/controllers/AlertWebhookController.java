package com.coding.platformapi.controllers;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.AlertWebhookService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Alertmanager 告警推送入口。Alertmanager 通过 HTTP 状态判断投递是否成功。
 * 请求体按原始字符串绑定，避免畸形 JSON 被全局异常处理器转换成 HTTP 200。
 */
@Tag(name = "告警", description = "Alertmanager webhook 接收")
@RestController
@RequestMapping("/alert")
@RequiredArgsConstructor
public class AlertWebhookController {

    private final AlertWebhookService service;

    /**
     * 接收 Alertmanager 的告警推送。
     *
     * @param authorization 请求携带的授权信息
     * @param clusterId 接收地址中指定的目标集群
     * @param rawBody 原始请求体
     * @return 鉴权失败返回 401，参数错误返回 400，入库失败返回 503，成功返回 200
     */
    @PostMapping("/webhook")
    @Operation(summary = "接收 Alertmanager 的告警推送（共享密钥鉴权；真实状态码）")
    public ResponseEntity<ResponseData<Map<String, Integer>>> webhook(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestParam(required = false) String clusterId,
            @RequestBody(required = false) String rawBody) {
        AlertWebhookService.Receipt receipt = service.receive(authorization, clusterId, rawBody);
        return switch (receipt.outcome()) {
            case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(new ResponseData<>(EnumResponseType.ALERT_WEBHOOK_UNAUTHORIZED.getCode(),
                            "告警接收端点鉴权失败。", null));
            case INVALID_CLUSTER -> ResponseEntity.badRequest()
                    .body(new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL.getCode(),
                            "请在 receiver 的 URL 中提供有效的 clusterId 查询参数。", null));
            case INVALID_BODY -> ResponseEntity.badRequest()
                    .body(new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL.getCode(),
                            "请求体不是 Alertmanager 的 webhook 信封（{version,status,alerts:[...]}）。", null));
            case RETRY -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new ResponseData<>(EnumResponseType.ERROR.getCode(), "告警落库失败，请重试。",
                            Map.of("accepted", receipt.accepted())));
            case ACCEPTED -> ResponseEntity.ok(new ResponseData<>(Map.of("accepted", receipt.accepted())));
        };
    }
}

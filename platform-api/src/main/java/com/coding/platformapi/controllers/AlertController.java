package com.coding.platformapi.controllers;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.models.AlertQueryRequest;
import com.coding.platformapi.services.AlertService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 告警列表（用户身份）。
 *
 * <p>与 {@link AlertWebhookController} 共享 {@code /alert} 前缀 —— 方法路径不冲突即合法。
 * 租户收窄在 {@link AlertService}：token 带 tenantInfo 时只看本租户命名空间，
 * 没有租户 claim（平台管理员）才看全部。
 */
@Tag(name = "告警", description = "告警列表")
@RestController
@RequestMapping("/alert")
@RequiredArgsConstructor
public class AlertController {

    private final AlertService alertService;

    /**
     * 指明告警、处理动作和备注。
     *
     * @param id 告警标识
     * @param action 处理动作
     * @param note 处理备注
     */
    @Schema(description = "告警处理操作与备注")
    public record HandlingRequest(
            @Schema(description = "告警标识") long id,
            @Schema(description = "处理动作") String action,
            @Schema(description = "处理备注") String note) {}

    /**
     * 查询告警处置记录。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 PlatformAlertEventMapper.HandlingEntry 列表
     */
    @Operation(summary = "查询告警处置记录")
    @PostMapping("/handling/list")
    public ResponseData<List<PlatformAlertEventMapper.HandlingEntry>> handlingList(@RequestBody HandlingRequest request) {
        return new ResponseData<>(alertService.handling(request.id(), null, null));
    }

    /**
     * 提交告警处置操作并返回最新记录。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 PlatformAlertEventMapper.HandlingEntry 列表
     */
    @Operation(summary = "提交告警处置操作并返回最新记录")
    @PostMapping("/handling/update")
    @Auditable(action = "alert:handle", target = "#request.id")
    public ResponseData<List<PlatformAlertEventMapper.HandlingEntry>> handlingUpdate(@RequestBody HandlingRequest request) {
        return new ResponseData<>(alertService.handling(request.id(), request.action(), request.note()));
    }

    /**
     * 告警列表（租户身份自动收窄到本租户命名空间）。
     *
     * @param req 请求参数
     * @return 封装在统一响应中的 PlatformAlertEvent 列表
     */
    @PostMapping("/list")
    @Operation(summary = "告警列表（租户身份自动收窄到本租户命名空间）")
    public ResponseData<List<PlatformAlertEvent>> list(@RequestBody AlertQueryRequest req) {
        return new ResponseData<>(alertService.list(req));
    }

    /**
     * 告警链路自检 —— 平台给自己投一条测试告警，验证整条链路。
     *
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 AlertService.SelfTestResult
     */
    @PostMapping("/self-test")
    @Operation(summary = "告警链路自检 —— 平台给自己投一条测试告警，验证整条链路")
    @Auditable(action = AuditAction.ALERT_SELF_TEST, target = "#clusterId")
    public ResponseData<AlertService.SelfTestResult> selfTest(@RequestParam String clusterId) {
        return new ResponseData<>(alertService.selfTest(clusterId));
    }

    /**
     * 删除告警记录（清测试数据）。
     *
     * @param id 记录标识
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "删除告警记录（清测试数据）")
    @Auditable(action = AuditAction.ALERT_DELETE, target = "#id")
    public ResponseData<Void> delete(@PathVariable long id) {
        alertService.delete(id);
        return new ResponseData<>();
    }
}

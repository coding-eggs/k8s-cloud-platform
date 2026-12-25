package com.coding.platformapi.controllers;

import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.SnapshotAutomationService;
import com.coding.platformapi.services.SnapshotAutomationService.Request;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 定时快照与恢复验证的管理面接口。 */
@Tag(name = "定时快照与恢复验证")
@RestController
@RequestMapping("/snapshot-automation")
@RequiredArgsConstructor
public class SnapshotAutomationController {
    private final SnapshotAutomationService service;

    /**
     * 查询快照计划和执行记录。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 SnapshotAutomationService.Overview
     */
    @Operation(summary = "查询快照计划和执行记录")
    @PostMapping("/overview")
    public ResponseData<SnapshotAutomationService.Overview> overview(@RequestBody Request request) {
        return new ResponseData<>(service.overview(request));
    }

    /**
     * 创建定时快照计划。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "创建定时快照计划")
    @PostMapping("/plan")
    @Auditable(action="volumesnapshot:plan", target="#request.pvcName")
    public ResponseData<Void> plan(@RequestBody Request request) {
        service.create(request);
        return new ResponseData<>();
    }

    /**
     * 暂停或恢复定时快照计划。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "暂停或恢复定时快照计划", description = "paused 为 true 时暂停计划，为 false 时恢复计划。")
    @PostMapping("/pause")
    @Auditable(action="volumesnapshot:pause", target="#request.id")
    public ResponseData<Void> pause(@RequestBody Request request) {
        service.pause(request);
        return new ResponseData<>();
    }

    /**
     * 发起快照恢复验证。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "发起快照恢复验证")
    @PostMapping("/verify")
    @Auditable(action="volumesnapshot:verify", target="#request.snapshotName")
    public ResponseData<Void> verify(@RequestBody Request request) {
        service.verify(request);
        return new ResponseData<>();
    }
}

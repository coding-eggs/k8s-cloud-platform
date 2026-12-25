package com.coding.platformapi.controllers;

import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.SnapshotAutomationService;
import com.coding.platformapi.services.SnapshotAutomationService.Request;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "定时快照与恢复验证")
@RestController
@RequestMapping("/snapshot-automation")
@RequiredArgsConstructor
public class SnapshotAutomationController {
    private final SnapshotAutomationService service;

    @Operation(summary = "查询快照计划和执行记录")
    @PostMapping("/overview")
    public ResponseData<SnapshotAutomationService.Overview> overview(@RequestBody Request request) {
        return new ResponseData<>(service.overview(request));
    }

    @Operation(summary = "创建定时快照计划")
    @PostMapping("/plan")
    @Auditable(action="volumesnapshot:plan", target="#request.pvcName")
    public ResponseData<Void> plan(@RequestBody Request request) {
        service.create(request);
        return new ResponseData<>();
    }

    @Operation(summary = "暂停或恢复定时快照计划", description = "paused 为 true 时暂停计划，为 false 时恢复计划。")
    @PostMapping("/pause")
    @Auditable(action="volumesnapshot:pause", target="#request.id")
    public ResponseData<Void> pause(@RequestBody Request request) {
        service.pause(request);
        return new ResponseData<>();
    }

    @Operation(summary = "发起快照恢复验证")
    @PostMapping("/verify")
    @Auditable(action="volumesnapshot:verify", target="#request.snapshotName")
    public ResponseData<Void> verify(@RequestBody Request request) {
        service.verify(request);
        return new ResponseData<>();
    }
}

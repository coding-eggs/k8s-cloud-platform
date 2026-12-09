package com.coding.platformapi.controllers;

import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.SnapshotAutomationService;
import com.coding.platformapi.services.SnapshotAutomationService.Request;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/snapshot-automation")
@RequiredArgsConstructor
public class SnapshotAutomationController {
    private final SnapshotAutomationService service;

    @PostMapping("/overview")
    public ResponseData<SnapshotAutomationService.Overview> overview(@RequestBody Request request) {
        return new ResponseData<>(service.overview(request));
    }

    @PostMapping("/plan")
    @Auditable(action="volumesnapshot:plan", target="#request.pvcName")
    public ResponseData<Void> plan(@RequestBody Request request) {
        service.create(request);
        return new ResponseData<>();
    }

    @PostMapping("/pause")
    @Auditable(action="volumesnapshot:pause", target="#request.id")
    public ResponseData<Void> pause(@RequestBody Request request) {
        service.pause(request);
        return new ResponseData<>();
    }

    @PostMapping("/verify")
    @Auditable(action="volumesnapshot:verify", target="#request.snapshotName")
    public ResponseData<Void> verify(@RequestBody Request request) {
        service.verify(request);
        return new ResponseData<>();
    }
}

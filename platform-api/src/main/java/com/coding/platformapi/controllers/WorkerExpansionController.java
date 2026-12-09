package com.coding.platformapi.controllers;

import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.k8s.K8sWorkerExpansionClient;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/nodes/expansion")
@RequiredArgsConstructor
public class WorkerExpansionController {
    private final K8sWorkerExpansionClient client;

    @PostMapping("/create")
    @Auditable(action="node:expansion:create", target="#request.clusterId")
    public ResponseData<List<WorkerExpansion.Status>> create(@RequestBody WorkerExpansion.Request request) {
        return new ResponseData<>(client.create(request));
    }

    @GetMapping("/list")
    public ResponseData<List<WorkerExpansion.Status>> list(@RequestParam String clusterId) {
        return new ResponseData<>(client.list(clusterId));
    }

    @PostMapping("/recheck")
    @Auditable(action="node:expansion:recheck", target="#request.jobId")
    public ResponseData<List<WorkerExpansion.Status>> recheck(@RequestBody WorkerExpansion.Target request) {
        return new ResponseData<>(client.recheck(request));
    }

    @PostMapping("/cancel")
    @Auditable(action="node:expansion:cancel", target="#request.jobId")
    public ResponseData<List<WorkerExpansion.Status>> cancel(@RequestBody WorkerExpansion.Target request) {
        return new ResponseData<>(client.cancel(request));
    }
}

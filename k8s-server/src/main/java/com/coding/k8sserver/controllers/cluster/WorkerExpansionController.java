package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.WorkerExpansionService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/nodes/expansion")
@RequiredArgsConstructor
public class WorkerExpansionController implements AccessBoundaryAware {
    private final WorkerExpansionService service;
    private final ResourceAccessResolver access;

    @Override
    public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    @PostMapping("/create")
    public ResponseData<List<WorkerExpansion.Status>> create(@RequestBody WorkerExpansion.Request request) {
        access.assertClusterAccess(request.clusterId());
        return new ResponseData<>(service.create(request));
    }

    @GetMapping("/list")
    public ResponseData<List<WorkerExpansion.Status>> list(@RequestParam String clusterId) {
        access.assertClusterAccess(clusterId);
        return new ResponseData<>(service.list(clusterId));
    }

    @PostMapping("/recheck")
    public ResponseData<List<WorkerExpansion.Status>> recheck(@RequestBody WorkerExpansion.Target request) {
        access.assertClusterAccess(request.clusterId());
        return new ResponseData<>(service.recheck(request));
    }

    @PostMapping("/cancel")
    public ResponseData<List<WorkerExpansion.Status>> cancel(@RequestBody WorkerExpansion.Target request) {
        access.assertClusterAccess(request.clusterId());
        return new ResponseData<>(service.cancel(request));
    }
}

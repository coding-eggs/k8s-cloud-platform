package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.WorkerExpansionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@Tag(name = "工作节点扩容")
@RestController
@RequestMapping("/nodes/expansion")
@RequiredArgsConstructor
public class WorkerExpansionController implements AccessBoundaryAware {
    private final WorkerExpansionService service;
    private final ResourceAccessResolver access;

    @Override
    public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    @Operation(summary = "创建工作节点扩容任务")
    @PostMapping("/create")
    public ResponseData<List<WorkerExpansion.Status>> create(@RequestBody WorkerExpansion.Request request) {
        access.assertClusterAccess(request.clusterId());
        return new ResponseData<>(service.create(request));
    }

    @Operation(summary = "查询集群的工作节点扩容记录")
    @GetMapping("/list")
    public ResponseData<List<WorkerExpansion.Status>> list(@RequestParam String clusterId) {
        access.assertClusterAccess(clusterId);
        return new ResponseData<>(service.list(clusterId));
    }

    @Operation(summary = "重新检查扩容节点的注册状态")
    @PostMapping("/recheck")
    public ResponseData<List<WorkerExpansion.Status>> recheck(@RequestBody WorkerExpansion.Target request) {
        access.assertClusterAccess(request.clusterId());
        return new ResponseData<>(service.recheck(request));
    }

    @Operation(summary = "取消扩容任务中尚未完成的节点注册", description = "已完成的节点注册保持不变。")
    @PostMapping("/cancel")
    public ResponseData<List<WorkerExpansion.Status>> cancel(@RequestBody WorkerExpansion.Target request) {
        access.assertClusterAccess(request.clusterId());
        return new ResponseData<>(service.cancel(request));
    }
}

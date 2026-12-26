package com.coding.platformapi.controllers;

import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.WorkerExpansionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 工作节点扩容的管理面接口。 */
@Tag(name = "工作节点扩容")
@RestController
@RequestMapping("/nodes/expansion")
@RequiredArgsConstructor
public class WorkerExpansionController {
    private final WorkerExpansionService service;

    /**
     * 创建工作节点扩容任务。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 WorkerExpansion.Status 列表
     */
    @Operation(summary = "创建工作节点扩容任务")
    @PostMapping("/create")
    @Auditable(action="node:expansion:create", target="#request.clusterId")
    public ResponseData<List<WorkerExpansion.Status>> create(@RequestBody WorkerExpansion.Request request) {
        return new ResponseData<>(service.create(request));
    }

    /**
     * 查询集群的工作节点扩容记录。
     *
     * @param clusterId 目标集群标识
     * @return 封装在统一响应中的 WorkerExpansion.Status 列表
     */
    @Operation(summary = "查询集群的工作节点扩容记录")
    @GetMapping("/list")
    public ResponseData<List<WorkerExpansion.Status>> list(@RequestParam String clusterId) {
        return new ResponseData<>(service.list(clusterId));
    }

    /**
     * 重新检查扩容节点的注册状态。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 WorkerExpansion.Status 列表
     */
    @Operation(summary = "重新检查扩容节点的注册状态")
    @PostMapping("/recheck")
    @Auditable(action="node:expansion:recheck", target="#request.jobId")
    public ResponseData<List<WorkerExpansion.Status>> recheck(@RequestBody WorkerExpansion.Target request) {
        return new ResponseData<>(service.recheck(request));
    }

    /**
     * 取消扩容任务中尚未完成的节点注册。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 WorkerExpansion.Status 列表
     */
    @Operation(summary = "取消扩容任务中尚未完成的节点注册", description = "已完成的节点注册保持不变。")
    @PostMapping("/cancel")
    @Auditable(action="node:expansion:cancel", target="#request.jobId")
    public ResponseData<List<WorkerExpansion.Status>> cancel(@RequestBody WorkerExpansion.Target request) {
        return new ResponseData<>(service.cancel(request));
    }
}

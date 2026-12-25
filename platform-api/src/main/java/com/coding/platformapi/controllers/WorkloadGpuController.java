package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.*;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.k8s.K8sComponentClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "工作负载 GPU 调度")
@RestController
@RequestMapping("/workloads")
@RequiredArgsConstructor
public class WorkloadGpuController {
    private final K8sComponentClient client;

    @Operation(summary = "查询工作负载可用的 GPU 规格")
    @PostMapping("/gpu-options")
    public ResponseData<GpuWorkloadOptions> options(@RequestBody WorkloadDTO body) {
        return new ResponseData<>(client.workloadGpuOptions(body));
    }

    @Operation(summary = "预览工作负载 GPU 调度结果")
    @PostMapping("/gpu-preview")
    public ResponseData<GpuSchedulingPreview> preview(@RequestBody WorkloadDTO body) {
        return new ResponseData<>(client.workloadGpuPreview(body));
    }
}

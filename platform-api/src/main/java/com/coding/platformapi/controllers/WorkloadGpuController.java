package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.*;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.k8s.K8sComponentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/workloads")
@RequiredArgsConstructor
public class WorkloadGpuController {
    private final K8sComponentClient client;

    @PostMapping("/gpu-options")
    public ResponseData<GpuWorkloadOptions> options(@RequestBody WorkloadDTO body) {
        return new ResponseData<>(client.workloadGpuOptions(body));
    }

    @PostMapping("/gpu-preview")
    public ResponseData<GpuSchedulingPreview> preview(@RequestBody WorkloadDTO body) {
        return new ResponseData<>(client.workloadGpuPreview(body));
    }
}

package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.k8s.K8sComponentClient;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/cluster/gpu-validations")
@RequiredArgsConstructor
public class GpuValidationController {
    private final K8sComponentClient client;

    @PostMapping
    public ResponseData<List<GpuValidationView>> list(@RequestBody Query query) {
        return new ResponseData<>(client.gpuValidations(query));
    }

    @PostMapping("/retest")
    public ResponseData<GpuValidationView> retest(@RequestBody Query query) {
        return new ResponseData<>(client.retestGpu(query));
    }

    @PostMapping("/log")
    public ResponseData<String> log(@RequestBody Query query) {
        return new ResponseData<>(client.gpuValidationLog(query));
    }
}

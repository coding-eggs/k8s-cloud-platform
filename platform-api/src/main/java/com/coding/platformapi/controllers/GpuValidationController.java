package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.k8s.K8sComponentClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@Tag(name = "GPU 验收")
@RestController
@RequestMapping("/cluster/gpu-validations")
@RequiredArgsConstructor
public class GpuValidationController {
    private final K8sComponentClient client;

    @Operation(summary = "查询 GPU 验收结果")
    @PostMapping
    public ResponseData<List<GpuValidationView>> list(@RequestBody Query query) {
        return new ResponseData<>(client.gpuValidations(query));
    }

    @Operation(summary = "重新执行 GPU 验收")
    @PostMapping("/retest")
    public ResponseData<GpuValidationView> retest(@RequestBody Query query) {
        return new ResponseData<>(client.retestGpu(query));
    }

    @Operation(summary = "读取 GPU 验收日志")
    @PostMapping("/log")
    public ResponseData<String> log(@RequestBody Query query) {
        return new ResponseData<>(client.gpuValidationLog(query));
    }
}

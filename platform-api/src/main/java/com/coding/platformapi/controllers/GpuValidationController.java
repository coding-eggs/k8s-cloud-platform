package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.GpuValidationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** GPU 验收的管理面接口。 */
@Tag(name = "GPU 验收")
@RestController
@RequestMapping("/cluster/gpu-validations")
@RequiredArgsConstructor
public class GpuValidationController {
    private final GpuValidationService service;

    /**
     * 查询 GPU 验收结果。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 GpuValidationView 列表
     */
    @Operation(summary = "查询 GPU 验收结果")
    @PostMapping
    public ResponseData<List<GpuValidationView>> list(@RequestBody Query query) {
        return new ResponseData<>(service.list(query));
    }

    /**
     * 重新执行 GPU 验收。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 GpuValidationView
     */
    @Operation(summary = "重新执行 GPU 验收")
    @PostMapping("/retest")
    public ResponseData<GpuValidationView> retest(@RequestBody Query query) {
        return new ResponseData<>(service.retest(query));
    }

    /**
     * 读取 GPU 验收日志。
     *
     * @param query 查询条件
     * @return 接口返回的文本及响应状态
     */
    @Operation(summary = "读取 GPU 验收日志")
    @PostMapping("/log")
    public ResponseData<String> log(@RequestBody Query query) {
        return new ResponseData<>(service.log(query));
    }
}

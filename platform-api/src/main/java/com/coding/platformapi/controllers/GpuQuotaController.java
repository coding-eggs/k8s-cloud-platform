package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Change;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Query;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.View;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.GpuQuotaService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** GPU 配额的管理面接口。 */
@Tag(name = "GPU 配额")
@RestController
@RequestMapping("/cluster/gpu-quotas")
@RequiredArgsConstructor
public class GpuQuotaController {
    private final GpuQuotaService service;

    /**
     * 查询命名空间各 GPU 规格的配额。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 View
     */
    @Operation(summary = "查询命名空间各 GPU 规格的配额")
    @PostMapping
    public ResponseData<View> read(@RequestBody Query query) {
        return new ResponseData<>(service.read(query));
    }

    /**
     * 应用命名空间 GPU 配额变更。
     *
     * @param change 变更内容
     * @return 统一响应，数据类型为 View
     */
    @Operation(summary = "应用命名空间 GPU 配额变更")
    @PostMapping("/apply")
    public ResponseData<View> apply(@RequestBody Change change) {
        return new ResponseData<>(service.apply(change));
    }
}

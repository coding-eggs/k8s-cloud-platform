package com.coding.platformapi.controllers;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sComponentClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** GPU 配额的管理面接口。 */
@Tag(name = "GPU 配额")
@RestController
@RequestMapping("/cluster/gpu-quotas")
@RequiredArgsConstructor
public class GpuQuotaController {
    private final K8sComponentClient client;
    private final NamespaceProtectionProperties protection;

    /**
     * 查询命名空间各 GPU 规格的配额。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 View
     */
    @Operation(summary = "查询命名空间各 GPU 规格的配额")
    @PostMapping
    public ResponseData<View> read(@RequestBody Query query) {
        return new ResponseData<>(client.gpuQuotas(query));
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
        checkWritable(change);
        return new ResponseData<>(client.applyGpuQuotas(change));
    }

    private void checkWritable(Change change) {
        if (protection.isProtected(change.namespace())) {
            throw new CloudPlatformException(
                    EnumResponseType.ERROR,"受保护的系统命名空间不可配置 GPU 配额");
        }
    }
}

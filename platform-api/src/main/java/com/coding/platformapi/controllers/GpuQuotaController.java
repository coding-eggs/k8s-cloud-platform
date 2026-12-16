package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sComponentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/cluster/gpu-quotas")
@RequiredArgsConstructor
public class GpuQuotaController {
    private final K8sComponentClient client;
    private final NamespaceProtectionProperties protection;

    @PostMapping
    public ResponseData<View> read(@RequestBody Query query) {
        return new ResponseData<>(client.gpuQuotas(query));
    }

    @PostMapping("/apply")
    public ResponseData<View> apply(@RequestBody Change change) {
        checkWritable(change);
        return new ResponseData<>(client.applyGpuQuotas(change));
    }

    @PostMapping("/disable-admission")
    public ResponseData<View> disable(@RequestBody Change change) {
        checkWritable(change);
        return new ResponseData<>(client.disableGpuQuotaAdmission(change));
    }

    @PostMapping("/enable-admission")
    public ResponseData<View> enable(@RequestBody Change change) {
        checkWritable(change);
        return new ResponseData<>(client.enableGpuQuotaAdmission(change));
    }

    private void checkWritable(Change change) {
        if (protection.isProtected(change.namespace())) throw new com.coding.common.exception.CloudPlatformException(
                com.coding.common.exception.EnumResponseType.ERROR,"受保护的系统命名空间不可配置 GPU 配额");
    }
}

package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Query;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.*;
import com.coding.k8sserver.services.GpuQuotaManagement;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 命名空间 GPU 申请的集群执行接口。 */
@Tag(name = "命名空间 GPU 申请")
@RestController
@RequiredArgsConstructor
public class GpuRequestOptionsController implements AccessBoundaryAware {
    private final GpuQuotaManagement management;
    private final ResourceAccessResolver access;
    private final NamespaceRequestMapper requests;

    /** 声明本控制器采用 UPSTREAM 访问边界，供端点授权检查使用。 */
    @Override public AccessBoundary accessBoundary() { return AccessBoundary.UPSTREAM; }

    /**
     * 查询命名空间可申请的 GPU 规格。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 GpuRequestOptions
     */
    @Operation(summary = "查询命名空间可申请的 GPU 规格")
    @PostMapping("/namespace-gpu-options")
    public ResponseData<GpuRequestOptions> options(@RequestBody Query query) {
        if (query.namespace() == null) {
            // 未指定空间时按可申请的集群清单校验，不对空名称做空间归属查询。
            if (requests.clusterChoices().stream().noneMatch(c -> c.clusterId().equals(query.clusterId()))) {
                throw new IllegalArgumentException("目标集群不可用");
            }
        } else {
            // 已指定空间时按调用身份核对访问范围，再查询可申请的 GPU 规格。
            access.resolveNamespacedAccessOrPlatform(null,query.clusterId(),query.namespace());
        }
        return new ResponseData<>(management.options(query));
    }
}

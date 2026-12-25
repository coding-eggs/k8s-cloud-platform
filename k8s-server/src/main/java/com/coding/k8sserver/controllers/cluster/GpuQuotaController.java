package com.coding.k8sserver.controllers.cluster;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.*;
import com.coding.k8sserver.services.GpuQuotaManagement;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** GPU 配额的集群执行接口。 */
@Tag(name = "GPU 配额")
@RestController
@RequestMapping("/components/gpu-quotas")
@RequiredArgsConstructor
public class GpuQuotaController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final GpuQuotaManagement management;


    /** 声明本控制器采用 PLATFORM 访问边界，供端点授权检查使用。 */
    @Override public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    /** 将配额策略校验异常映射为接口错误响应。 */
    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseData<String> invalidPolicy(RuntimeException failure) {
        return new ResponseData<>(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION.getCode(),
                failure.getMessage(),null);
    }

    /**
     * 查询命名空间各 GPU 规格的配额。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 View
     */
    @Operation(summary = "查询命名空间各 GPU 规格的配额")
    @PostMapping
    public ResponseData<View> read(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(management.read(query));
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
        access.assertClusterAccess(change.clusterId());
        return new ResponseData<>(management.apply(change));
    }

}

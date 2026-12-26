package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.ResourceSearch.Query;
import com.coding.common.models.k8s.dto.ResourceSearch.Results;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.ResourceLookupService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 资源检索的管理面接口。 */
@Tag(name = "资源检索")
@RestController
@RequestMapping("/resource-lookup")
@RequiredArgsConstructor
public class ResourceLookupController {

    private final ResourceLookupService lookup;

    /**
     * 按名称检索应用。
     *
     * @param q 查询条件
     * @return 统一响应，数据类型为 Results
     */
    @Operation(summary = "按名称检索应用")
    @PostMapping("/applications")
    public ResponseData<Results> applications(@RequestBody Query q) {
        return new ResponseData<>(lookup.applications(q));
    }

    /**
     * 按名称检索 Pod。
     *
     * @param q 查询条件
     * @return 统一响应，数据类型为 Results
     */
    @Operation(summary = "按名称检索 Pod")
    @PostMapping("/pods")
    public ResponseData<Results> pods(@RequestBody Query q) {
        return new ResponseData<>(lookup.pods(q));
    }

    /**
     * 按名称检索工作负载。
     *
     * @param q 查询条件
     * @return 统一响应，数据类型为 Results
     */
    @Operation(summary = "按名称检索工作负载")
    @PostMapping("/workloads")
    public ResponseData<Results> workloads(@RequestBody Query q) {
        return new ResponseData<>(lookup.workloads(q));
    }
}

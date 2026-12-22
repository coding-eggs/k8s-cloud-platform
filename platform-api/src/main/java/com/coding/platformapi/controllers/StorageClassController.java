package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.StorageClassDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.platformapi.services.StorageClassService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 存储类详情及默认设置仅供平台管理。租户表单可按有效分配查询名称候选。
 */
@Tag(name = "资源管理-StorageClass", description = "平台管理存储类，租户可查询名称候选")
@RestController
@RequestMapping("/storageclasses")
@RequiredArgsConstructor
public class StorageClassController {

    private final StorageClassService storageClassService;

    @PostMapping("/options")
    @Operation(summary = "查询当前命名空间可选的存储类名称")
    public ResponseData<?> options(@RequestBody StorageClassDTO body,
                                   @RequestParam(defaultValue = "false") boolean includeAvailability) {
        if (includeAvailability) {
            return new ResponseData<>(storageClassService.availability(body.getTenantId(), body.getClusterId(), body.getNamespace()));
        }
        return new ResponseData<>(storageClassService.options(body.getTenantId(), body.getClusterId(), body.getNamespace()));
    }

    @PostMapping("/list")
    @Operation(summary = "列出 StorageClass")
    public ResponseData<List<StorageClassDTO>> list(@RequestBody StorageClassDTO body) {
        //body 携带 tenantId/clusterId（集群级，无 namespace），与 k8s-server wire 同构，原样透传
        return new ResponseData<>(storageClassService.list(body));
    }

    @GetMapping("/{name}")
    @Operation(summary = "查询 StorageClass")
    public ResponseData<StorageClassDTO> get(@PathVariable String name,
                                             @RequestParam String tenantId,
                                             @RequestParam String clusterId) {
        return new ResponseData<>(storageClassService.get(name, tenantId, clusterId));
    }

    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询 StorageClass YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId) {
        return new ResponseData<>(storageClassService.yaml(name, tenantId, clusterId));
    }

    @PostMapping("/{name}/default")
    @Operation(summary = "设为/取消集群默认存储类",
            description = "改注解 storageclass.kubernetes.io/is-default-class；isDefault=true 时清掉该集群其它已默认的 SC（单默认）。仅平台管理员。")
    @Auditable(action = AuditAction.STORAGECLASS_SET_DEFAULT)
    public ResponseData<StorageClassDTO> setDefault(@PathVariable String name,
                                                    @RequestParam boolean isDefault,
                                                    @RequestParam String tenantId,
                                                    @RequestParam String clusterId) {
        return new ResponseData<>(storageClassService.setDefault(name, isDefault, tenantId, clusterId));
    }

}

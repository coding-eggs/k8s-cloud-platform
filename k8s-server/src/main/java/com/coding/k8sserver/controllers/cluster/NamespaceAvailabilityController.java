package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.admin.AdminNamespaceKeyRequest;
import com.coding.common.models.system.ResponseData;
import com.coding.common.utils.K8sNaming;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.services.K8sProvisioningService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 命名空间可用性的集群执行接口。 */
@Tag(name = "命名空间可用性")
@RestController
@RequiredArgsConstructor
public class NamespaceAvailabilityController implements AccessBoundaryAware {
    private final K8sProvisioningService provisioning;

    /** 声明本控制器采用 UPSTREAM 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

    /** 仅返回名称是否可申请，platform-api 校验租户身份及目标集群。 */
    @Operation(summary = "检查集群中的命名空间名称是否可用")
    @PostMapping("/namespace-availability")
    public ResponseData<Boolean> available(@RequestBody AdminNamespaceKeyRequest req) {
        K8sNaming.validateRawName(req.getNamespace(), "", "namespace");
        return new ResponseData<>(provisioning.namespaceUid(req.getClusterId(), req.getNamespace()) == null);
    }
}

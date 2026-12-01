package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.admin.AdminNamespaceKeyRequest;
import com.coding.common.models.system.ResponseData;
import com.coding.common.utils.K8sNaming;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.services.K8sProvisioningService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class NamespaceAvailabilityController implements AccessBoundaryAware {
    private final K8sProvisioningService provisioning;

    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

    /** 仅返回名称是否可申请，platform-api 校验租户身份及目标集群。 */
    @PostMapping("/namespace-availability")
    public ResponseData<Boolean> available(@RequestBody AdminNamespaceKeyRequest req) {
        K8sNaming.validateRawName(req.getNamespace(), "", "namespace");
        return new ResponseData<>(provisioning.namespaceUid(req.getClusterId(), req.getNamespace()) == null);
    }
}

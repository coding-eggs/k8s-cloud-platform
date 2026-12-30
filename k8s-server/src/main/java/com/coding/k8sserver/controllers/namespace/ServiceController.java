package com.coding.k8sserver.controllers.namespace;

import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.controllers.base.AbstractNamespacedResourceController;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 命名空间域 - Service（双模访问，边界=分配表）。约定同 ConfigMapController。
 */
@Tag(name = "资源管理-Service", description = "命名空间内 Service（双模访问，边界=分配表）")
@RestController
@RequestMapping("/services")
public class ServiceController extends AbstractNamespacedResourceController<ServiceDTO> {

    private final RestrictedResourceAccess restricted;

    public ServiceController(KubernetesOperationsFactory operationsFactory, ResourceAccessResolver accessResolver,
                             RestrictedResourceAccess restricted) {
        super(operationsFactory, accessResolver);
        this.restricted = restricted;
    }

    @Override
    protected void beforeCreate(ServiceDTO body, String clusterId) {
        BusinessResourcePolicy.checkExposure(body.getType(), body.getExternalIps(), restricted::canManage);
    }

    @Override
    protected void beforeUpdate(ServiceDTO body, String clusterId) {
        BusinessResourcePolicy.checkExposure(body.getType(), body.getExternalIps(), restricted::canManage);
    }

    @Override
    protected ResourceType resourceType() {
        return ResourceType.SERVICE;
    }

}

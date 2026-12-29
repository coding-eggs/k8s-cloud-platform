package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.PersistentVolumeDTO;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.controllers.base.AbstractClusterResourceController;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 集群级持久卷使用 {@link AccessBoundary#UPSTREAM}，允许租户通过平台 API 查询已绑定的卷。
 *
 * <p>执行面检查集群注册状态，使用管理客户端读取持久卷。上游 {@code PersistentVolumeService}
 * 在租户视图下核对命名空间的有效分配，以及持久卷与当前 PVC 的双向绑定关系。
 * 直接访问执行面会绕过上游的租户过滤，不能向租户开放该入口。
 */
@Tag(name = "集群域-PersistentVolume", description = "集群级持久卷（边界=集群注册表；租户收窄在上游服务层）")
@RestController
@RequestMapping("/persistentvolumes")
public class PersistentVolumeController extends AbstractClusterResourceController<PersistentVolumeDTO> {

    public PersistentVolumeController(KubernetesOperationsFactory operationsFactory, ResourceAccessResolver accessResolver) {
        super(operationsFactory, accessResolver);
    }

    @Override
    protected ResourceType resourceType() {
        return ResourceType.PERSISTENT_VOLUME;
    }

    /** 声明本控制器采用 UPSTREAM 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

}

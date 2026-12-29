package com.coding.k8sserver.middleware;

import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 实例、账号、对外访问共用同一次身份和命名空间判定，租户视图不能回退到管理员凭据。 */
@Component
@RequiredArgsConstructor
final class MiddlewareClients {
    private final ResourceAccessResolver access;
    private final KubernetesClientFactory clients;

    KubernetesClient namespaced(String tenantId, String clusterId, String namespace) {
        ResourceAccessResolver.AccessContext ctx =
                access.resolveNamespacedAccessOrPlatform(tenantId, clusterId, namespace);
        // 以校验后的访问模式选择客户端，不能直接用请求携带的租户标识选择凭据。
        KubernetesClient client = ctx.adminMode()
                ? clients.getAdminClient(clusterId)
                : clients.getTenantClient(clusterId, ctx.tenantId());
        if (client == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "租户上下文不可用（租户可能已停用），请联系管理员");
        }
        return client;
    }

    /** CRD 属于集群级资源。只探测路由类型是否已安装，路由本身仍用当前视图的身份操作。 */
    boolean crdInstalled(String clusterId, ResourceDefinitionContext ctx) {
        return AuditTrail.verifying(() -> clients.getAdminClient(clusterId)
                .apiextensions().v1().customResourceDefinitions()
                .withName(ctx.getPlural() + "." + ctx.getGroup()).get() != null);
    }
}

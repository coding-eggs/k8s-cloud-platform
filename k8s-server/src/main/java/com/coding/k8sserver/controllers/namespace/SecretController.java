package com.coding.k8sserver.controllers.namespace;

import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import com.coding.k8sserver.components.ExecutionIdentity;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.operations.core.CoreV1SecretOperations;
import com.coding.k8sserver.services.BusinessCredentials;
import com.coding.k8sserver.components.ResourceAccessResolver.AccessContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.SecretDTO;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.controllers.base.AbstractNamespacedResourceController;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 命名空间域 - Secret（双模访问，边界=分配表）。约定同 ConfigMapController。
 */
@Tag(name = "资源管理-Secret", description = "命名空间内 Secret（双模访问，边界=分配表）")
@RestController
@RequestMapping("/secrets")
public class SecretController extends AbstractNamespacedResourceController<SecretDTO> {

    private final BusinessCredentials credentials;
    private final ExecutionIdentity identity;

    public SecretController(KubernetesOperationsFactory operationsFactory, ResourceAccessResolver accessResolver,
                            BusinessCredentials credentials, ExecutionIdentity identity) {
        super(operationsFactory, accessResolver);
        this.credentials = credentials;
        this.identity = identity;
    }

    @Override
    protected CoreV1SecretOperations ops(AccessContext ctx, String clusterId) {
        BusinessCredentials.Scope scope =
                credentials.namespaceScope(clusterId, ctx.adminMode() ? null : ctx.tenantId());
        return ((CoreV1SecretOperations) super.ops(ctx, clusterId)).withPolicy(scope::purpose);
    }

    /**
     * 查看 Secret 原值。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 SecretDTO
     */
    @Operation(summary = "查看 Secret 原值", description = "需要 tenant:secret:reveal 权限。响应包含敏感数据。")
    @PostMapping("/{name}/reveal")
    public ResponseData<SecretDTO> reveal(@PathVariable String name, @RequestParam(required = false) String tenantId,
                                          @RequestParam String clusterId, @RequestParam String namespace) {
        AccessContext ctx = resolve(tenantId, clusterId, namespace);
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (identity.recheck(auth, "tenant:secret:reveal") == null) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, "没有查看 Secret 原值的权限");
        }
        return new ResponseData<>(ops(ctx, clusterId).reveal(namespace, name));
    }

    @Override
    protected ResourceType resourceType() {
        return ResourceType.SECRET;
    }


    /**
     * 处理无法解析的 Secret 请求。解析异常可能包含凭据，禁止记录请求片段或将异常原文返回给调用方。
     *
     * @return 只含格式错误码和固定提示的响应
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseData<Void> invalidSecret() {
        return new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL.getCode(), "Secret 请求格式不正确", null);
    }
}

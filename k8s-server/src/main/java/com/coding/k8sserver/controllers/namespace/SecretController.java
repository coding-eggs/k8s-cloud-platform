package com.coding.k8sserver.controllers.namespace;

import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.http.converter.HttpMessageNotReadableException;
import com.coding.common.components.jwt.PermissionAuthorityNames;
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

    public SecretController(KubernetesOperationsFactory operationsFactory, ResourceAccessResolver accessResolver,
                            BusinessCredentials credentials) {
        super(operationsFactory, accessResolver);
        this.credentials = credentials;
    }

    @Override
    protected CoreV1SecretOperations ops(AccessContext ctx, String clusterId) {
        var scope = credentials.namespaceScope(clusterId, ctx.adminMode() ? null : ctx.tenantId());
        return ((CoreV1SecretOperations) super.ops(ctx, clusterId)).withPolicy(scope::purpose);
    }

    @PostMapping("/{name}/reveal")
    public ResponseData<SecretDTO> reveal(@PathVariable String name, @RequestParam(required = false) String tenantId,
                                          @RequestParam String clusterId, @RequestParam String namespace) {
        var ctx = resolve(tenantId, clusterId, namespace);
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getAuthorities().stream().noneMatch(authority ->
                PermissionAuthorityNames.perm("tenant:secret:reveal").equals(authority.getAuthority())))
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, "没有查看 Secret 原值的权限");
        return new ResponseData<>(ops(ctx, clusterId).reveal(namespace, name));
    }

    @Override
    protected ResourceType resourceType() {
        return ResourceType.SECRET;
    }


    // JSON 解析异常可能携带原始凭据，禁止打印请求片段或返回异常值。
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseData<Void> invalidSecret() {
        return new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL.getCode(), "Secret 请求格式不正确", null);
    }
}

package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.SeaweedAdminSecretRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8sserver.components.SeaweedAdminSecretObjects;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import static com.coding.k8sserver.components.install.InstallSecrets.isBlank;

/** 在 SeaweedFS 管理台开启时准备登录凭据，升级时沿用已有口令。 */
@Component("seaweedfs")
@RequiredArgsConstructor
public final class SeaweedLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    /** 由执行面生成缺失的凭据，平台安装参数只引用 Secret 名。 */
    public void seaweedAdminSecret(SeaweedAdminSecretRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "SeaweedFS admin Secret 参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        Secret existing = client.secrets().inNamespace(request.getNamespace())
                .withName(request.getSecretName()).get();
        if (existing != null && SeaweedAdminSecretObjects.hasCredentials(existing.getData())) {
            return;   // 已存在：升级/重装沿用原口令，不轮换
        }
        // 仅在凭据缺失时生成随机口令并写回目标 Secret。
        client.secrets().inNamespace(request.getNamespace())
                .resource(SeaweedAdminSecretObjects.build(request.getNamespace(), request.getSecretName()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
    }
}

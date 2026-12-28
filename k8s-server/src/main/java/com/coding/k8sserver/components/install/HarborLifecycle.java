package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.HarborExternalSecretsRequestDTO;
import com.coding.common.models.k8s.dto.HarborSecretsRequestDTO;
import com.coding.common.models.k8s.dto.TlsSecretRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8sserver.components.HarborExternalSecretObjects;
import com.coding.k8sserver.components.HarborSecretObjects;
import com.coding.k8sserver.components.TlsSecretObjects;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static com.coding.k8sserver.components.install.InstallSecrets.isBlank;

/** 管理 Harbor 的初始化凭据、外部依赖口令及 HTTPS 证书。 */
@Component("harbor")
@RequiredArgsConstructor
public final class HarborLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    @Override
    public void preflight(ComponentInstallRequestDTO request) {
        // Harbor 不发布 Istio Service，只能根据集群当前的 443 映射判断入口是否可用。
        ExternalGatewayReconciler.preflight(clientFactory, request, true);
    }

    /** 已初始化的仓库缺失凭据时必须人工恢复，不能用新的随机口令覆盖。 */
    public void harborSecrets(HarborSecretsRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Harbor Secret 参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        Secret existing = client.secrets().inNamespace(request.getNamespace())
                .withName(request.getSecretName()).get();
        if (existing != null && HarborSecretObjects.hasAllKeys(existing.getData())) {
            return;   // 已存在：升级/重装沿用原口令，不轮换
        }
        // harbor-core 存在时，重新生成的口令和加密密钥与已有数据库不匹配。
        boolean initialized = client.apps().deployments()
                .inNamespace(request.getNamespace()).withName("harbor-core").get() != null;
        // 即使检测到已初始化的实例，仍按原顺序在拒绝生成新口令前检查命名空间。
        ensureNamespace(client, request.getNamespace());
        if (initialized) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "管理口令 Secret 丢失，Harbor 已初始化：重新生成的口令与库里的哈希不一致。"
                            + "请人工按 Harbor 官方方式重置管理员口令 / secretKey 后再安装");
        }
        // 首次安装时一次生成管理员口令和 secretKey。
        client.secrets().inNamespace(request.getNamespace())
                .resource(HarborSecretObjects.build(request.getNamespace(), request.getSecretName()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
    }

    /** 仅读取平台操作所需的管理员口令，Secret 或口令缺失时返回空值。 */
    public String harborAdminPassword(HarborSecretsRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Harbor Secret 参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        Secret secret = client.secrets().inNamespace(request.getNamespace())
                .withName(request.getSecretName()).get();
        // 只提取管理员登录口令，内部加密密钥不随结果返回。
        String encoded = secret == null || secret.getData() == null
                ? null : secret.getData().get(HarborSecretObjects.ADMIN_PASSWORD_KEY);
        if (encoded == null || encoded.isBlank()) {
            return null;
        }
        return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
    }

    /** 保持先数据库再 Redis 的顺序，前一项失败即停止。 */
    public void harborExternalSecrets(HarborExternalSecretsRequestDTO request) {
        if (isBlank(request.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Harbor 外部依赖参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 此时 Helm 尚未创建命名空间，外部凭据先于 Chart 写入。
        ensureNamespace(client, request.getNamespace());

        if (request.isDatabaseExternal()) {
            // 口令留空时仅校验上次写入的数据库凭据。
            databaseSecret(client, request);
        }
        if (request.isRedisExternal()) {
            // 外部 Redis 使用独立的用户名、口令和 Secret 键。
            redisSecret(client, request);
        }
    }

    /** 外部 PostgreSQL 未提供新口令时，旧 Secret 必须含有可用口令。 */
    private static void databaseSecret(KubernetesClient client, HarborExternalSecretsRequestDTO request) {
        if (isBlank(request.getDatabaseSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Harbor 外部数据库 Secret 名不完整");
        }
        if (isBlank(request.getDatabasePassword())) {
            // 未提交新口令时校验已有 Secret，不能只判断 Secret 是否存在。
            Secret existing = client.secrets().inNamespace(request.getNamespace())
                    .withName(request.getDatabaseSecretName()).get();
            if (!HarborExternalSecretObjects.hasValue(existing,
                    HarborExternalSecretObjects.DB_PASSWORD_KEY)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "外部数据库口令为空且 Secret 不存在：" + request.getNamespace() + "/"
                                + request.getDatabaseSecretName() + "（首次安装必须填写口令）");
            }
        } else {
            // 显式提交了数据库口令，按 Harbor Chart 约定的键写入目标 Secret。
            client.secrets().inNamespace(request.getNamespace())
                    .resource(HarborExternalSecretObjects.buildDatabase(request.getNamespace(),
                            request.getDatabaseSecretName(), request.getDatabasePassword()))
                    .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        }
    }

    /** 复用 Redis 口令时不修改用户名，显式提交口令才写入 Secret。 */
    private static void redisSecret(KubernetesClient client, HarborExternalSecretsRequestDTO request) {
        if (isBlank(request.getRedisSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Harbor 外部 Redis Secret 名不完整");
        }
        if (isBlank(request.getRedisPassword())) {
            // Redis 复用已有口令时不重写用户名，也不创建空 Secret。
            Secret existing = client.secrets().inNamespace(request.getNamespace())
                    .withName(request.getRedisSecretName()).get();
            if (!HarborExternalSecretObjects.hasValue(existing,
                    HarborExternalSecretObjects.REDIS_PASSWORD_KEY)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "外部 Redis 口令为空且 Secret 不存在：" + request.getNamespace() + "/"
                                + request.getRedisSecretName() + "（首次安装必须填写口令）");
            }
        } else {
            // 用户名和新口令一起写入 Redis 专用 Secret。
            client.secrets().inNamespace(request.getNamespace())
                    .resource(HarborExternalSecretObjects.buildRedis(request.getNamespace(),
                            request.getRedisSecretName(), request.getRedisUsername(),
                            request.getRedisPassword()))
                    .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        }
    }

    /** 首次安装时 helm --create-namespace 还没跑：平台要写的 Secret 会因命名空间不存在而失败 */
    private static void ensureNamespace(KubernetesClient client, String namespace) {
        if (client.namespaces().withName(namespace).get() == null) {
            // 首装时写入凭据早于 Helm 创建命名空间，仅在缺失时创建。
            client.namespaces().resource(new NamespaceBuilder()
                            .withNewMetadata().withName(namespace).endMetadata().build())
                    .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        }
    }

    /** 在指定的命名空间内写入 Harbor HTTPS 使用的证书和私钥。 */
    public void tlsSecret(TlsSecretRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "证书 Secret 参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // Gateway 的证书引用指向监听所在的命名空间，按请求定位 Secret。
        client.secrets().inNamespace(request.getNamespace())
                .resource(TlsSecretObjects.build(request.getNamespace(), request.getSecretName(),
                        request.getCertPem(), request.getKeyPem()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
    }
}

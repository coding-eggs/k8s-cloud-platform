package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.k8sserver.components.SecretConsumers;
import com.coding.k8sserver.components.ThanosObjstoreObjects;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/** Thanos 和 Tempo 共用的凭据读取和消费方滚动更新，明文只在本次调用内传递。 */
@Slf4j
final class InstallSecrets {

    private InstallSecrets() {
    }

    /** 从来源 Secret 中按约定的键对提取访问凭据，缺失时保留来源定位信息。 */
    static String[] credentials(KubernetesClient client, String namespace, String secretName) {
        // 按调用方选择的命名空间读取源凭据，不能误用目标 Secret。
        Secret source = client.secrets().inNamespace(namespace)
                .withName(secretName).get();
        if (source == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "凭证 Secret 不存在：" + namespace + "/" + secretName);
        }
        // 支持的键对和解码规则由 Thanos、Tempo 共同使用。
        String[] credentials = ThanosObjstoreObjects.findCredentials(source.getData());
        if (credentials == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "凭证 Secret 缺少可识别的 access key / secret key（支持："
                            + ThanosObjstoreObjects.supportedKeyPairs() + "）");
        }
        return credentials;
    }

    /** 让消费方重新读取已更新的 Secret。同步失败时上报错误，避免将仍使用旧配置的 Pod 视为更新成功。 */
    static void rollSecretConsumers(KubernetesClient client, String namespace, String secretName,
                                    String contentHash) {
        List<String> rolled;
        try {
            // 只滚动引用该 Secret 且模板摘要与本次内容不一致的工作负载。
            rolled = SecretConsumers.alignConsumers(client, namespace, secretName, contentHash);
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "配置 Secret 已更新，但滚动消费方失败，请核对相关 Pod 是否已加载新配置", e);
        }
        if (!rolled.isEmpty()) {
            log.info("配置 Secret 变更，已滚动重启消费方（{}/{}）：{}", namespace, secretName, rolled);
        }
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

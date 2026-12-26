package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewarePasswordRequestDTO;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.coding.k8sserver.middleware.MiddlewareResources.writeDataSecret;

/** 使用实例 Secret 中的旧口令调用 Milvus，成功后再回写新口令。 */
final class MilvusInstancePassword {
    private MilvusInstancePassword() {
    }

    static void change(KubernetesClient client, MiddlewarePasswordRequestDTO req) {
        String authSecret = req.getName() + MilvusMiddlewareAdapter.AUTH_SECRET_SUFFIX;
        Secret secret = client.secrets().inNamespace(req.getNamespace()).withName(authSecret).get();
        if (secret == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "实例没有开启鉴权（找不到 Secret " + authSecret + "），无法改密码");
        }
        String username = decoded(secret, "username");
        String oldPassword = decoded(secret, "password");
        if (!notBlank(oldPassword)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "鉴权 Secret 缺少 password 键（" + authSecret + "），请人工核对");
        }
        String endpoint = "http://" + req.getName() + "-milvus." + req.getNamespace() + ".svc:19530";
        // Secret 未提供用户名时仍使用 root，接口拒绝时保留原 Secret。
        MilvusPasswordClient.update(endpoint, notBlank(username) ? username : "root",
                oldPassword, req.getNewPassword());
        // Milvus 已经改成功：Secret 必须跟着变，否则连接信息给出的还是旧口令
        Map<String, String> data = new LinkedHashMap<>();
        data.put("username", notBlank(username) ? username : "root");
        data.put("password", req.getNewPassword());
        writeDataSecret(client, req.getNamespace(), authSecret, data, req.getInstanceId());
    }

    /** Secret 的某个键（base64 解出来的明文）；缺失返回 null */
    private static String decoded(Secret secret, String key) {
        if (secret == null || secret.getData() == null) {
            return null;
        }
        String value = secret.getData().get(key);
        if (value == null || value.isBlank()) {
            return null;
        }
        return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}

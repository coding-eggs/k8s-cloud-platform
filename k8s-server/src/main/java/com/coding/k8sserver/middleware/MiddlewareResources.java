package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.Objects;

/** 实例资源写入、删除与就绪判断，所有操作使用调用方已选定的集群客户端。 */
@Slf4j
final class MiddlewareResources {
    private MiddlewareResources() {
    }

    /**
     * SSA 前必须去掉 {@code metadata.managedFields}：把 GET 到的对象原样回写会被 apiserver 拒
     * （{@code metadata.managedFields must be nil}，真集群验证踩过）。
     */
    static void stripApplyMetadata(GenericKubernetesResource live) {
        if (live.getMetadata() != null) {
            live.getMetadata().setManagedFields(null);
        }
    }

    /** 使用平台生成的初始密码创建实例凭据，名称与引用凭据的 CR 保持一致。 */
    static void writeSecret(KubernetesClient client, MiddlewareCreateRequestDTO req) {
        if (req.getPassword() == null || req.getPassword().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少初始密码");
        }
        Secret secret = new SecretBuilder()
                .withNewMetadata()
                .withName(secretName(req))
                .withNamespace(req.getNamespace())
                .addToLabels("platform.coding/managed-by", "middleware")
                .addToLabels("platform.coding/middleware-instance", req.getInstanceId())
                .endMetadata()
                .addToStringData("password", req.getPassword())
                .build();
        client.secrets().inNamespace(req.getNamespace()).resource(secret).createOrReplace();
    }

    /** 写一组字符串键值 Secret（带平台受管标签，便于跟随实例清理）。 */
    static void writeDataSecret(KubernetesClient client, String namespace, String name,
                                 Map<String, String> data, String instanceId) {
        SecretBuilder builder = new SecretBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(namespace)
                .addToLabels("platform.coding/managed-by", "middleware")
                .addToLabels("platform.coding/middleware-instance", instanceId == null ? "-" : instanceId)
                .endMetadata();
        data.forEach(builder::addToStringData);
        client.secrets().inNamespace(namespace).resource(builder.build()).createOrReplace();
    }

    /** 回滚时保留原异常，主动删除时由调用方汇总凭据的清理结果。 */
    static boolean deleteSecretQuietly(KubernetesClient client, String namespace, String name) {
        return tryDelete("Secret", () -> client.secrets().inNamespace(namespace).withName(name).delete());
    }

    /** 仅用于创建补偿和附属资源清理。主资源仍按原规则遇到失败就停止。 */
    static boolean deleteQuietly(KubernetesClient client, CustomResourceDefinitionContext crd,
                                 String namespace, String name) {
        return tryDelete(crd.getKind(), () -> client.genericKubernetesResources(crd)
                .inNamespace(namespace).withName(name).delete());
    }

    /** 先撤销采集配置，再清理 Service。前者失败时仍继续第二步。 */
    static boolean deleteMetricsResources(KubernetesClient client, String namespace, String name) {
        // 采集资源共用实例派生名，两个删除结果分别记录，任一未确认都需保留重试机会。
        String resourceName = MetricsResources.resourceName(name);
        boolean monitor = deleteQuietly(client, MetricsResources.SERVICE_MONITOR, namespace, resourceName);
        boolean service = tryDelete("Service",
                () -> client.services().inNamespace(namespace).withName(resourceName).delete());
        return monitor && service;
    }

    /** 不存在的资源允许重复清理。集群错误可能包含请求、凭据或地址，只记录类型与状态码。 */
    private static boolean tryDelete(String kind, Runnable deletion) {
        try {
            deletion.run();
            return true;
        } catch (KubernetesClientException failure) {
            if (failure.getCode() == 404) {
                return true;
            }
            log.warn("中间件 {} 清理失败，状态码 {}，异常类型 {}", kind, failure.getCode(),
                    failure.getClass().getSimpleName());
        } catch (RuntimeException failure) {
            log.warn("中间件 {} 清理失败，异常类型 {}", kind, failure.getClass().getSimpleName());
        }
        return false;
    }

    /** 主资源已处理，附属资源仍有未确认项时通知平台保留实例台账供重试。 */
    static void requireCleanupComplete(boolean complete) {
        if (!complete) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "实例主资源已处理，附属资源清理未完成，请检查集群权限和连接后重试删除");
        }
    }

    static String secretName(MiddlewareCreateRequestDTO req) {
        return req.getName() + "-credentials";
    }

    static String secretName(MiddlewareDeleteRequestDTO req) {
        return req.getName() + "-credentials";
    }

    static boolean podReady(Pod pod) {
        if (pod.getStatus() == null || pod.getStatus().getConditions() == null) {
            return false;
        }
        return pod.getStatus().getConditions().stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()))
                && Objects.equals(pod.getStatus().getPhase(), "Running");
    }
}

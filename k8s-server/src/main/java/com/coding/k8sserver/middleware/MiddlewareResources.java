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
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.Map;
import java.util.Objects;

/** 实例资源写入、删除与就绪判断，所有操作使用调用方已选定的集群客户端。 */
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

    static void deleteSecretQuietly(KubernetesClient client, String namespace, String name) {
        try {
            client.secrets().inNamespace(namespace).withName(name).delete();
        } catch (RuntimeException ignored) {
            // 清理是尽力而为：Secret 不存在或已删都不影响主流程
        }
    }

    /** 继续沿用原清理语义。主资源删除也使用该路径，失败后仍继续的风险见 R01-F09。 */
    static void deleteQuietly(KubernetesClient client, CustomResourceDefinitionContext crd,
                                      String namespace, String name) {
        try {
            client.genericKubernetesResources(crd).inNamespace(namespace).withName(name).delete();
        } catch (RuntimeException ignored) {
            // 保留既有的尽力清理策略，调用方不据此判断资源是否已经删除。
        }
    }

    static void deleteMetricsResourcesQuietly(KubernetesClient client, String namespace, String name) {
        // 先撤销采集配置再清除指标 Service，名称与创建阶段一致。
        String resourceName = MetricsResources.resourceName(name);
        deleteQuietly(client, MetricsResources.SERVICE_MONITOR, namespace, resourceName);
        try {
            client.services().inNamespace(namespace).withName(resourceName).delete();
        } catch (RuntimeException ignored) {
            // 采集资源是附属物：删不到（或集群没有该 CRD）都不影响实例删除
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

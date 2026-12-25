package com.coding.k8sserver.app;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.List;
import java.util.Map;

/** 每个使用 HTTPS 的业务空间对应一个只允许 ListenerSet 引用平台证书的授权，不复制 Secret。 */
final class AppGatewayGrant {
    private static final String GROUP = "gateway.networking.k8s.io";
    private static final String OWNER = "platform.coding/ingress-tls";
    static final CustomResourceDefinitionContext CRD = new CustomResourceDefinitionContext.Builder()
            .withGroup(GROUP).withVersion("v1").withKind("ReferenceGrant")
            .withPlural("referencegrants").withScope("Namespaced").build();

    private AppGatewayGrant() {
    }

    static String grantName(String namespace) {
        return "platform-ingress-tls." + namespace;
    }

    static GenericKubernetesResource desired(String namespace, String uid) {
        return desired(namespace, uid, AppGatewayHttps.DEFAULTS);
    }

    static GenericKubernetesResource desired(String namespace, String uid, AppGatewayHttps.Settings settings) {
        GenericKubernetesResource grant = new GenericKubernetesResource();
        grant.setApiVersion(GROUP + "/v1");
        grant.setKind("ReferenceGrant");
        grant.setMetadata(new ObjectMetaBuilder()
                .withName(grantName(namespace)).withNamespace(AppGatewayHttps.SECRET_NAMESPACE)
                .addToLabels(OWNER, namespace)
                .withOwnerReferences(new OwnerReferenceBuilder().withApiVersion("v1").withKind("Namespace")
                        .withName(namespace).withUid(uid).build())
                .build());
        grant.setAdditionalProperty("spec", Map.of(
                "from", List.of(Map.of("group", GROUP, "kind", "ListenerSet", "namespace", namespace)),
                "to", List.of(Map.of("group", "", "kind", "Secret", "name", settings.secretName()))));
        return grant;
    }

    private static boolean owned(GenericKubernetesResource grant, String ns) {
        ObjectMeta metadata = grant.getMetadata();
        return metadata != null && metadata.getLabels() != null && ns.equals(metadata.getLabels().get(OWNER))
                && metadata.getOwnerReferences() != null && metadata.getOwnerReferences().stream().anyMatch(owner ->
                "v1".equals(owner.getApiVersion()) && "Namespace".equals(owner.getKind()) && ns.equals(owner.getName()));
    }

    /**
     * 监听写入失败时只能回退本次写入的版本，避免覆盖并发变更。
     *
     * @param written 本次写入后返回的资源，供回退时核对版本
     * @param previousSpec 写入前的资源规格
     */
    record Change(GenericKubernetesResource written, Object previousSpec) {
        void rollback(KubernetesClient client) {
            if (previousSpec == null) {
                remove(client, written);
            } else {
                written.setAdditionalProperty("spec", previousSpec);
                client.genericKubernetesResources(CRD).inNamespace(AppGatewayHttps.SECRET_NAMESPACE)
                        .resource(written).lockResourceVersion().update();
            }
        }
    }

    /** 检查网关授权归属并准备应用访问所需的授权。 */
    static Change ensure(KubernetesClient client, String ns, Namespace namespace, AppGatewayHttps.Settings settings) {
        if (AppGatewayHttps.SECRET_NAMESPACE.equals(ns)) {
            return null;
        }
        // 使用实际命名空间的身份信息建立授权，缺失 UID 时不能仅按名称继续。
        if (namespace == null || namespace.getMetadata() == null || !ns.equals(namespace.getMetadata().getName())
                || namespace.getMetadata().getUid() == null || namespace.getMetadata().getUid().isBlank()
                || namespace.getMetadata().getDeletionTimestamp() != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "命名空间已删除或无有效 UID，无法授权引用平台证书");
        }
        String uid = namespace.getMetadata().getUid();
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> op =
                client.genericKubernetesResources(CRD).inNamespace(AppGatewayHttps.SECRET_NAMESPACE);
        GenericKubernetesResource existing = op.withName(grantName(ns)).get();
        GenericKubernetesResource grant = desired(ns, uid, settings);
        if (existing == null) {
            return new Change(op.resource(grant).create(), null);
        }
        Object previousSpec = existing.getAdditionalProperties().get("spec");
        Object nextSpec = grant.getAdditionalProperties().get("spec");
        // 同名授权还需核对所有者引用，不能覆盖正在删除或归属不符的资源。
        if (!owned(existing, ns) || existing.getMetadata().getDeletionTimestamp() != null
                || !grant.getMetadata().getOwnerReferences().equals(existing.getMetadata().getOwnerReferences())
                || !sameScope(previousSpec, ns, uid, settings)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "平台证书引用授权存在冲突，请检查 " + AppGatewayHttps.SECRET_NAMESPACE + " 中的 ReferenceGrant " + grantName(ns));
        }
        if (nextSpec.equals(previousSpec)) {
            return null;
        }
        existing.setAdditionalProperty("spec", nextSpec);
        return new Change(op.resource(existing).lockResourceVersion().update(), previousSpec);
    }

    /** 只允许切换单个目标 Secret，拒绝接管来源或权限范围被改动的授权。 */
    private static boolean sameScope(Object previous, String ns, String uid, AppGatewayHttps.Settings settings) {
        if (!(previous instanceof Map<?, ?> spec) || !(spec.get("to") instanceof List<?> targets)
                || targets.size() != 1 || !(targets.getFirst() instanceof Map<?, ?> target)
                || !(target.get("name") instanceof String name) || name.isBlank()) {
            return false;
        }
        GenericKubernetesResource expected = desired(ns, uid, new AppGatewayHttps.Settings(settings.hostname(), name));
        return previous.equals(expected.getAdditionalProperties().get("spec"));
    }

    static void revoke(KubernetesClient client, String ns) {
        if (AppGatewayHttps.SECRET_NAMESPACE.equals(ns)) {
            return;
        }
        GenericKubernetesResource grant = client.genericKubernetesResources(CRD).inNamespace(AppGatewayHttps.SECRET_NAMESPACE)
                .withName(grantName(ns)).get();
        if (grant != null && owned(grant, ns)) {
            remove(client, grant);
        }
    }

    static void remove(KubernetesClient client, GenericKubernetesResource grant) {
        client.genericKubernetesResources(CRD).inNamespace(AppGatewayHttps.SECRET_NAMESPACE)
                .resource(grant).lockResourceVersion().delete();
    }
}

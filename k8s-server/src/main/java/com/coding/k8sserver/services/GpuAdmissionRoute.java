package com.coding.k8sserver.services;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import com.coding.k8sserver.components.IngressListenerSetObjects;
import com.coding.k8sserver.components.IstioGatewayCertificate;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import com.coding.k8sserver.services.GpuAdmissionPorts.Binding;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.coding.k8sserver.services.GpuAdmissionPorts.NS;
import static com.coding.k8sserver.services.GpuAdmissionPorts.SERVICE;

/** GPU 独占 ListenerSet，不修改普通应用、Harbor 的监听或路由。 */
@Component
@RequiredArgsConstructor
class GpuAdmissionRoute {
    static final String GROUP = "gateway.networking.k8s.io";
    static final String HEADER = "X-Platform-Gpu-Cluster";
    static final String PATH = "/admission/gpu/";
    static final String KEY = "gw-[A-Za-z0-9_-]{43}";
    private static final String LABEL = "platform.coding/managed-by";
    private static final String OWNER = "gpu-admission";
    private static final String CLUSTER = "platform.coding/gpu-cluster";
    private static final String ACCESS = "ingress.platform.coding/ports";
    private static final SecureRandom RANDOM = new SecureRandom();
    static final CustomResourceDefinitionContext ROUTE = crd("HTTPRoute", "httproutes");
    static final CustomResourceDefinitionContext GRANT = crd("ReferenceGrant", "referencegrants");
    static final CustomResourceDefinitionContext LISTENER = IngressListenerSetObjects.CRD;
    private final GpuQuotaWebhookProperties settings;

    private static CustomResourceDefinitionContext crd(String kind, String plural) {
        return new CustomResourceDefinitionContext.Builder().withGroup(GROUP).withVersion("v1").withKind(kind)
                .withPlural(plural).withScope("Namespaced").build();
    }

    static String newBinding() {
        byte[] entropy = new byte[32];
        RANDOM.nextBytes(entropy);
        return "gw-" + Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
    }

    static String name(Binding b) { return "platform-gpu-admission-" + b.port(); }

    record Target(AppGatewayHttps.Settings tls, int backendPort) {}

    Target target(Binding b) {
        var gateway = b.client().genericKubernetesResources(ExternalGatewayObjects.CRD).inNamespace(NS)
                .withName(SERVICE).get();
        if (!Map.of(ACCESS, "true").equals(ExternalGatewayObjects.allowedListenerLabelsOf(gateway)))
            throw new IllegalStateException("管理集群的 external-gateway 未启用平台 ListenerSet");
        var tls = ExternalGatewayObjects.applicationHttps(gateway);
        IstioGatewayCertificate.verify(b.client(), tls);
        var svc = b.client().services().inNamespace(settings.backendNamespace()).withName(settings.getServiceName()).get();
        if (svc == null || svc.getSpec() == null || "ExternalName".equals(svc.getSpec().getType())
                || svc.getMetadata().getDeletionTimestamp() != null)
            throw new IllegalStateException("请核对 GPU_ADMISSION_SERVICE_NAMESPACE 和 GPU_ADMISSION_SERVICE_NAME 对应的 k8s-server Service");
        var ports = svc.getSpec().getPorts().stream().filter(p -> "TCP".equals(p.getProtocol())).toList();
        int chosen = settings.getBackendPort();
        if (chosen == 0 && ports.size() == 1) chosen = ports.getFirst().getPort();
        if (chosen == 0) chosen = 8080;
        for (var p : ports) if (p.getPort() == chosen) return new Target(tls, chosen);
        throw new IllegalStateException("无法确定 k8s-server 的 HTTP Service 端口，请配置 GPU_ADMISSION_BACKEND_PORT");
    }

    Map<String,Object> listener(Binding b, Target target) {
        var tls = Map.of("mode", "Terminate", "certificateRefs", List.of(Map.of(
                "group", "", "kind", "Secret", "namespace", NS, "name", target.tls().secretName())));
        return Map.of("parentRef", Map.of("group", GROUP, "kind", "Gateway", "namespace", NS, "name", SERVICE),
                "listeners", List.of(Map.of("name", name(b), "port", b.port(), "protocol", "HTTPS",
                        "hostname", target.tls().hostname(), "tls", tls,
                        "allowedRoutes", Map.of("namespaces", Map.of("from","Same")))));
    }

    Map<String,Object> route(Binding b, Target target, String binding, String marker) {
        if (!validMarker(marker, b.cluster())) throw new IllegalArgumentException("无效的 GPU 网关标识");
        if (binding == null || !binding.matches(KEY)) throw new IllegalArgumentException("无效的 GPU 回调标识");
        var parent = Map.of("group", GROUP, "kind", "ListenerSet", "name", name(b), "sectionName", name(b));
        var match = Map.of("method", "POST", "path", Map.of("type", "Exact", "value", PATH + binding));
        var filter = Map.of("type", "RequestHeaderModifier", "requestHeaderModifier",
                Map.of("set", List.of(Map.of("name", HEADER, "value", marker))));
        var backend = Map.of("group", "", "kind", "Service", "name", settings.getServiceName(),
                "port", target.backendPort(), "weight", 1);
        return Map.of("parentRefs", List.of(parent), "hostnames", List.of(target.tls().hostname()),
                "rules", List.of(Map.of("matches", List.of(match), "filters", List.of(filter), "backendRefs", List.of(backend))));
    }

    private Map<String,Object> grant(Target target) {
        return Map.of("from", List.of(Map.of("group", GROUP, "kind", "ListenerSet", "namespace", settings.backendNamespace())),
                "to", List.of(Map.of("group", "", "kind", "Secret", "name", target.tls().secretName())));
    }

    void ensure(Binding b, Target target, String binding) {
        String namespace = settings.backendNamespace();
        var ns = new NamespaceBuilder().withNewMetadata().withName(namespace)
                .addToLabels(ACCESS, "true").endMetadata().build();
        // 独立字段管理者，同值共享，不抢占管理员或应用的标签。
        b.client().namespaces().resource(ns).fieldManager(name(b)).serverSideApply();
        if (!NS.equals(namespace)) sync(b, GRANT, grant(target), true);
        sync(b, LISTENER, listener(b, target), true);
        String marker = currentMarker(b);
        if (marker == null) marker = b.cluster() + "." + newBinding();
        sync(b, ROUTE, route(b, target, binding, marker), true);
    }

    String verify(Binding b, Target target, String binding) {
        if (!NS.equals(settings.backendNamespace())) sync(b, GRANT, grant(target), false);
        sync(b, LISTENER, listener(b, target), false);
        String marker = currentMarker(b);
        sync(b, ROUTE, route(b, target, binding, marker), false);
        return marker;
    }

    static boolean validMarker(String marker, String cluster) {
        return marker != null && marker.startsWith(cluster + ".") && marker.substring(cluster.length() + 1).matches(KEY);
    }

    /** 独立的网关标识，实际路径即便被记录，也不能经其他普通代理路由重放。 */
    private String currentMarker(Binding b) {
        var existing = read(b, ROUTE);
        if (existing == null) return null;
        Object value = existing.get("spec", "rules", 0, "filters", 0, "requestHeaderModifier", "set", 0, "value");
        if (value instanceof String marker && validMarker(marker, b.cluster())) return marker;
        throw new IllegalStateException("已有 GPU 回调路由标识异常，请检查 " + name(b));
    }

    String currentBinding(Binding b) {
        var existing = read(b, ROUTE);
        if (existing == null) return null;
        Object path = existing.get("spec", "rules", 0, "matches", 0, "path", "value");
        if (path instanceof String p && p.startsWith(PATH) && p.substring(PATH.length()).matches(KEY))
            return p.substring(PATH.length());
        throw new IllegalStateException("已有 GPU 回调路由路径异常，请检查 " + name(b));
    }

    private String namespace(CustomResourceDefinitionContext crd) {
        return crd == GRANT ? NS : settings.backendNamespace();
    }

    private Resource<GenericKubernetesResource> handle(Binding b, CustomResourceDefinitionContext crd) {
        return b.client().genericKubernetesResources(crd).inNamespace(namespace(crd)).withName(name(b));
    }

    private GenericKubernetesResource read(Binding b, CustomResourceDefinitionContext crd) {
        var obj = handle(b, crd).get();
        if (obj == null) return null;
        var meta = obj.getMetadata();
        if (!OWNER.equals(meta.getLabels().get(LABEL)) || !b.cluster().equals(meta.getAnnotations().get(CLUSTER))
                || meta.getDeletionTimestamp() != null || !meta.getOwnerReferences().isEmpty()) {
            throw new IllegalStateException("回调资源 " + crd.getKind() + "/" + name(b) + " 归属冲突或正在删除");
        }
        return obj;
    }

    private void sync(Binding b, CustomResourceDefinitionContext crd, Map<String,Object> spec, boolean write) {
        var existing = read(b, crd);
        if (existing != null && Objects.equals(existing.getAdditionalProperties().get("spec"), spec)) return;
        if (!write) throw new IllegalStateException("GPU 回调资源缺失或已变化：" + crd.getKind() + "/" + name(b));
        var obj = new GenericKubernetesResource();
        obj.setApiVersion(GROUP + "/v1");
        obj.setKind(crd.getKind());
        obj.setMetadata(new ObjectMetaBuilder(existing == null ? null : existing.getMetadata())
                .withName(name(b)).withNamespace(namespace(crd)).addToLabels(LABEL, OWNER)
                .addToAnnotations(CLUSTER, b.cluster()).build());
        obj.setAdditionalProperty("spec", spec);
        var op = b.client().genericKubernetesResources(crd).inNamespace(namespace(crd)).resource(obj);
        if (existing == null) op.create();
        else op.lockResourceVersion().update();
    }

    void remove(Binding b) {
        for (var crd : List.of(ROUTE, LISTENER, GRANT)) {
            if (crd == GRANT && NS.equals(settings.backendNamespace())) continue;
            var obj = read(b, crd);
            if (obj == null) continue;
            b.client().genericKubernetesResources(crd).inNamespace(namespace(crd)).resource(obj).lockResourceVersion().delete();
            if (handle(b, crd).get() != null) throw new IllegalStateException("等待 GPU 回调资源完成删除");
        }
        var ns = b.client().namespaces().withName(settings.backendNamespace()).get();
        if (ns != null && ns.getMetadata().getDeletionTimestamp() == null) {
            var clear = new NamespaceBuilder().withNewMetadata().withName(settings.backendNamespace()).endMetadata().build();
            b.client().namespaces().resource(clear).fieldManager(name(b)).serverSideApply();
        }
    }
}

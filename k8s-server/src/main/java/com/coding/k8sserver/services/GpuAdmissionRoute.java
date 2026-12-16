package com.coding.k8sserver.services;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import com.coding.k8sserver.components.IngressListenerSetObjects;
import com.coding.k8sserver.components.IstioGatewayCertificate;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import com.coding.k8sserver.services.GpuAdmissionPorts.Binding;
import com.google.common.hash.Hashing;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.coding.k8sserver.services.GpuAdmissionPorts.NS;
import static com.coding.k8sserver.services.GpuAdmissionPorts.SERVICE;

/** 复用应用的 HTTPS 监听，只维护各集群的精确 POST 回调路由。 */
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
    static final String APP_LISTENER = "platform-ingress";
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

    static String name(Binding b) {
        return "platform-gpu-admission-" + Hashing.sha256().hashString(b.cluster(), StandardCharsets.UTF_8)
                .toString().substring(0, 32);
    }

    record Target(AppGatewayHttps.Settings tls, int backendPort) {}

    Target target(Binding b) {
        var gateway = b.client().genericKubernetesResources(ExternalGatewayObjects.CRD).inNamespace(NS)
                .withName(SERVICE).get();
        if (!Map.of(ACCESS, "true").equals(ExternalGatewayObjects.allowedListenerLabelsOf(gateway)))
            throw new IllegalStateException("管理集群的 external-gateway 未启用平台 ListenerSet");
        var tls = ExternalGatewayObjects.applicationHttps(gateway);
        IstioGatewayCertificate.verify(b.client(), tls);
        var listener = b.client().genericKubernetesResources(LISTENER).inNamespace(b.namespace())
                .withName(APP_LISTENER).get();
        var route = b.client().genericKubernetesResources(ROUTE).inNamespace(b.namespace()).withName(b.service()).get();
        int chosen = publishedBackend(b, tls, listener, route);
        var svc = b.client().services().inNamespace(b.namespace()).withName(b.service()).get();
        if (svc == null || svc.getSpec() == null || "ExternalName".equals(svc.getSpec().getType())
                || !ownedByApp(svc.getMetadata(), b)
                || svc.getSpec().getPorts().stream().noneMatch(p -> "TCP".equals(p.getProtocol()) && p.getPort() == chosen))
            throw new IllegalStateException("应用网关后端与已发布的 k8s-server Service 不匹配");
        if (settings.getBackendPort() != 0 && settings.getBackendPort() != chosen)
            throw new IllegalStateException("GPU_ADMISSION_BACKEND_PORT 与应用已发布的后端端口不一致");
        return new Target(tls, chosen);
    }

    private static boolean ownedByApp(ObjectMeta meta, Binding b) {
        return meta != null && meta.getDeletionTimestamp() == null && meta.getLabels() != null
                && b.appId().equals(meta.getLabels().get("platform.coding/app"))
                && b.key().equals(meta.getLabels().get("platform.coding/app-node"));
    }

    /** 必须有应用真实发布的 HTTPS 路由，不能仅凭端口分配表中的一行放宽白名单。 */
    static int publishedBackend(Binding b, AppGatewayHttps.Settings tls, GenericKubernetesResource ls,
                                GenericKubernetesResource route) {
        String section = AppGatewayHttps.sectionName(b.port());
        if (ls == null || ls.getMetadata() == null || ls.getMetadata().getDeletionTimestamp() != null
                || !SERVICE.equals(ls.get("spec", "parentRef", "name"))
                || !NS.equals(ls.get("spec", "parentRef", "namespace"))
                || !(ls.get("spec", "listeners") instanceof List<?> listeners)
                || listeners.stream().noneMatch(entry -> entry instanceof Map<?, ?> l
                    && section.equals(l.get("name")) && Integer.valueOf(b.port()).equals(l.get("port"))
                    && "HTTPS".equals(l.get("protocol")) && tls.hostname().equals(l.get("hostname"))
                    && l.get("tls") instanceof Map<?,?> termination && "Terminate".equals(termination.get("mode"))
                    && termination.get("certificateRefs") instanceof List<?> refs && refs.size() == 1
                    && refs.getFirst() instanceof Map<?,?> ref && NS.equals(ref.get("namespace"))
                    && tls.secretName().equals(ref.get("name"))))
            throw new IllegalStateException("未找到与应用端口、域名和证书一致的 HTTPS 监听，请先发布 k8s-server");
        if (route == null || !ownedByApp(route.getMetadata(), b)
                || !"ListenerSet".equals(route.get("spec","parentRefs",0,"kind"))
                || !APP_LISTENER.equals(route.get("spec","parentRefs",0,"name"))
                || !section.equals(route.get("spec","parentRefs",0,"sectionName"))
                || !(route.get("spec","rules") instanceof List<?> rules) || rules.size() != 1
                || !(route.get("spec","rules",0,"backendRefs") instanceof List<?> backends) || backends.size() != 1
                || !b.service().equals(route.get("spec","rules",0,"backendRefs",0,"name"))
                || !(route.get("spec","rules",0,"backendRefs",0,"port") instanceof Number port))
            throw new IllegalStateException("请先发布 k8s-server 的网关 HTTPS 并确认路由仅指向该服务");
        var ns = route.get("spec","rules",0,"backendRefs",0,"namespace");
        var kind = route.get("spec","rules",0,"backendRefs",0,"kind");
        if ((ns != null && !b.namespace().equals(ns)) || (kind != null && !"Service".equals(kind)))
            throw new IllegalStateException("回调入口只能指向本命名空间的 k8s-server Service");
        if (route.get("spec","rules",0,"matches") != null) {
            Object prefix = route.get("spec","rules",0,"matches",0,"path","value");
            if (!"PathPrefix".equals(route.get("spec","rules",0,"matches",0,"path","type"))
                    || !(prefix instanceof String path) || !PATH.startsWith(path.endsWith("/") ? path : path + "/"))
                throw new IllegalStateException("k8s-server 网关 HTTPS 的路径前缀须覆盖 /admission/gpu");
        }
        return port.intValue();
    }

    Map<String,Object> route(Binding b, Target target, String binding, String marker) {
        if (!validMarker(marker, b.cluster())) throw new IllegalArgumentException("无效的 GPU 网关标识");
        if (binding == null || !binding.matches(KEY)) throw new IllegalArgumentException("无效的 GPU 回调标识");
        var parent = Map.of("group", GROUP, "kind", "ListenerSet", "name", APP_LISTENER, "sectionName", AppGatewayHttps.sectionName(b.port()));
        var match = Map.of("method", "POST", "path", Map.of("type", "Exact", "value", PATH + binding));
        var filter = Map.of("type", "RequestHeaderModifier", "requestHeaderModifier",
                Map.of("set", List.of(Map.of("name", HEADER, "value", marker))));
        var backend = Map.of("group", "", "kind", "Service", "name", b.service(),
                "port", target.backendPort(), "weight", 1);
        return Map.of("parentRefs", List.of(parent), "hostnames", List.of(target.tls().hostname()),
                "rules", List.of(Map.of("matches", List.of(match), "filters", List.of(filter), "backendRefs", List.of(backend))));
    }

    void ensure(Binding b, Target target, String binding) {
        String marker = currentMarker(b);
        if (marker == null) marker = b.cluster() + "." + newBinding();
        sync(b, route(b, target, binding, marker), true);
    }

    String verify(Binding b, Target target, String binding) {
        String marker = currentMarker(b);
        sync(b, route(b, target, binding, marker), false);
        return marker;
    }

    static boolean validMarker(String marker, String cluster) {
        return marker != null && marker.startsWith(cluster + ".") && marker.substring(cluster.length() + 1).matches(KEY);
    }

    /** 独立的网关标识，实际路径即便被记录，也不能经其他普通代理路由重放。 */
    private String currentMarker(Binding b) {
        var existing = read(b);
        if (existing == null) return null;
        Object value = existing.get("spec", "rules", 0, "filters", 0, "requestHeaderModifier", "set", 0, "value");
        if (value instanceof String marker && validMarker(marker, b.cluster())) return marker;
        throw new IllegalStateException("已有 GPU 回调路由标识异常，请检查 " + name(b));
    }

    String currentBinding(Binding b) {
        var existing = read(b);
        if (existing == null) return null;
        Object path = existing.get("spec", "rules", 0, "matches", 0, "path", "value");
        if (path instanceof String p && p.startsWith(PATH) && p.substring(PATH.length()).matches(KEY))
            return p.substring(PATH.length());
        throw new IllegalStateException("已有 GPU 回调路由路径异常，请检查 " + name(b));
    }

    private Resource<GenericKubernetesResource> handle(Binding b) {
        return b.client().genericKubernetesResources(ROUTE).inNamespace(b.namespace()).withName(name(b));
    }

    private GenericKubernetesResource read(Binding b) {
        var obj = handle(b).get();
        if (obj == null) return null;
        var meta = obj.getMetadata();
        if (!OWNER.equals(meta.getLabels().get(LABEL)) || !b.cluster().equals(meta.getAnnotations().get(CLUSTER))
                || meta.getDeletionTimestamp() != null || !meta.getOwnerReferences().isEmpty()) {
            throw new IllegalStateException("回调资源 " + ROUTE.getKind() + "/" + name(b) + " 归属冲突或正在删除");
        }
        return obj;
    }

    private void sync(Binding b, Map<String,Object> spec, boolean write) {
        var existing = read(b);
        if (existing != null && Objects.equals(existing.getAdditionalProperties().get("spec"), spec)) return;
        if (!write) throw new IllegalStateException("GPU 回调资源缺失或已变化：" + ROUTE.getKind() + "/" + name(b));
        var obj = new GenericKubernetesResource();
        obj.setApiVersion(GROUP + "/v1");
        obj.setKind(ROUTE.getKind());
        obj.setMetadata(new ObjectMetaBuilder(existing == null ? null : existing.getMetadata())
                .withName(name(b)).withNamespace(b.namespace()).addToLabels(LABEL, OWNER)
                .addToAnnotations(CLUSTER, b.cluster()).build());
        obj.setAdditionalProperty("spec", spec);
        var op = b.client().genericKubernetesResources(ROUTE).inNamespace(b.namespace()).resource(obj);
        if (existing == null) op.create();
        else op.lockResourceVersion().update();
    }

    void remove(Binding b) {
        var obj = read(b);
        if (obj == null) return;
        b.client().genericKubernetesResources(ROUTE).inNamespace(b.namespace()).resource(obj).lockResourceVersion().delete();
        if (handle(b).get() != null) throw new IllegalStateException("等待 GPU 回调路由完成删除");
    }
}

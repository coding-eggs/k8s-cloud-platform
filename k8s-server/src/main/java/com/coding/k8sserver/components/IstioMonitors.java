package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionList;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.DaemonSetList;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Istio 组件安装完毕后维护采集规则；Prometheus 后装时重放同一过程。 */
public final class IstioMonitors {
    private static final String NS = "istio-system";
    private static final String GATEWAY = "external-gateway";
    private static final String API_VERSION = "monitoring.coreos.com/v1";

    /** 区分不同网格组件使用的采集规则。 */
    enum Rule {
        INGRESS("istio-external-gateway", "app.kubernetes.io/instance", GATEWAY, "http-envoy-prom", "/stats/prometheus"),
        CNI("istio-cni", "k8s-app", "istio-cni-node", "metrics", "/metrics"),
        ZTUNNEL("istio-ztunnel", "app", "ztunnel", "ztunnel-stats", "/metrics"),
        WAYPOINT("istio-waypoint", "gateway.istio.io/managed", "istio.io-mesh-controller", "metrics", "/stats/prometheus"),
        ISTIOD("istio-istiod", "app", "istiod", "http-monitoring", "/metrics");

        final String name;
        final Map<String, Object> selector;
        final String port;
        final String path;

        Rule(String name, String label, String value, String port, String path) {
            this.name = name;
            this.selector = Map.of("matchLabels", Map.of(label, value));
            this.port = port;
            this.path = path;
        }

        boolean matchesSelector(Object existing) {
            return selector.equals(existing) || (this == INGRESS && Map.of("matchLabels",
                    Map.of("gateway.networking.k8s.io/gateway-name", GATEWAY)).equals(existing));
        }
    }

    private static CustomResourceDefinitionContext crd(String kind, String plural) {
        return new CustomResourceDefinitionContext.Builder().withGroup("monitoring.coreos.com").withVersion("v1")
                .withKind(kind).withPlural(plural).withScope("Namespaced").build();
    }

    private static final CustomResourceDefinitionContext POD = crd("PodMonitor", "podmonitors");
    private static final CustomResourceDefinitionContext SERVICE = crd("ServiceMonitor", "servicemonitors");

    private IstioMonitors() {}

    /**
     * 核对并同步服务网格的监控采集对象。
     *
     * @param client 访问目标集群的客户端
     * @param installingIstio 是否由 Istio 安装流程调用。安装 Istio 时要求平台网关已存在，采集规则所需的 CRD 缺失时返回提示
     * @return 安装 Istio 时需要后续补建采集规则的提示，没有提示时返回 {@code null}
     */
    public static String reconcile(KubernetesClient client, boolean installingIstio) {
        Deployment gateway = client.apps().deployments().inNamespace(NS).withName(GATEWAY).get();
        if (!belongsTo(gateway, GATEWAY)) {
            if (installingIstio) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "未找到平台 Helm release 的 external-gateway Deployment");
            }
            return null;
        }

        NonNamespaceOperation<CustomResourceDefinition,
                CustomResourceDefinitionList, Resource<CustomResourceDefinition>> crds =
                client.apiextensions().v1().customResourceDefinitions();
        boolean pods = crds.withName("podmonitors.monitoring.coreos.com").get() != null;
        boolean services = crds.withName("servicemonitors.monitoring.coreos.com").get() != null;
        OwnerReference istiod = null;
        if (pods || services) {
            // 两类采集规则均可能引用 istiod，先核对其 Service 的 Helm 发布归属。
            istiod = owner(client.services().inNamespace(NS).withName("istiod").get(), "istiod");
        }
        if (pods) {
            // 入口 PodMonitor 归属网关 Deployment，使用实际 UID 建立属主引用。
            ensure(client, Rule.INGRESS, owner(gateway, GATEWAY));
            NonNamespaceOperation<DaemonSet, DaemonSetList, Resource<DaemonSet>> daemonSets =
                    client.apps().daemonSets().inNamespace(NS);
            // 核对 CNI DaemonSet 的发布归属后，将其设为对应 PodMonitor 的属主。
            ensure(client, Rule.CNI, owner(daemonSets.withName("istio-cni-node").get(), "istio-cni"));
            // ztunnel 采集规则绑定自身 DaemonSet 的 UID，独立于 CNI 规则。
            ensure(client, Rule.ZTUNNEL, owner(daemonSets.withName("ztunnel").get(), "ztunnel"));
            // Waypoint 的 PodMonitor 使用前面核实的 istiod Service 作为属主。
            ensure(client, Rule.WAYPOINT, istiod);
        }
        if (services) {
            // 仅在集群已提供 ServiceMonitor 时维护 istiod 的服务采集规则。
            ensure(client, Rule.ISTIOD, istiod);
        }
        if (pods && services) {
            return null;
        }
        String missing = !pods && !services ? "PodMonitor 和 ServiceMonitor" : (!pods ? "PodMonitor" : "ServiceMonitor");
        if (!installingIstio) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Prometheus 安装后缺少 " + missing + " CRD");
        }
        return "缺少 " + missing + " CRD，待平台安装 Prometheus 后补建采集规则";
    }

    private static boolean belongsTo(HasMetadata resource, String release) {
        return resource != null && release.equals(resource.getMetadata().getAnnotations().get("meta.helm.sh/release-name"));
    }

    private static OwnerReference owner(HasMetadata resource, String release) {
        if (!belongsTo(resource, release)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少 Istio 采集规则属主，release=" + release);
        }
        return new OwnerReferenceBuilder().withApiVersion(resource.getApiVersion()).withKind(resource.getKind())
                .withName(resource.getMetadata().getName()).withUid(resource.getMetadata().getUid()).build();
    }

    private static void ensure(KubernetesClient client, Rule rule, OwnerReference owner) {
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> monitors =
                client.genericKubernetesResources(rule == Rule.ISTIOD ? SERVICE : POD).inNamespace(NS);
        for (int attempt = 1; ; attempt++) {
            GenericKubernetesResource existing = monitors.withName(rule.name).get();
            GenericKubernetesResource wanted = desired(rule, existing, owner);
            if (wanted.equals(existing)) {
                return;
            }
            try {
                if (existing == null) {
                    monitors.resource(wanted).create();
                }
                else {
                    monitors.resource(wanted).update();
                }
                return;
            } catch (KubernetesClientException e) {
                // 仅在写入冲突时继续重试，达到尝试上限后向调用方报告原始失败。
                if (e.getCode() != 409 || attempt >= 3) {
                    throw e;
                }
            }
        }
    }

    /** 构造服务网格使用的目标采集配置。 */
    static GenericKubernetesResource desired(Rule rule, GenericKubernetesResource existing, OwnerReference owner) {
        GenericKubernetesResource result = new GenericKubernetesResource();
        result.setApiVersion(API_VERSION);
        result.setKind(rule == Rule.ISTIOD ? "ServiceMonitor" : "PodMonitor");
        String endpointsKey = rule == Rule.ISTIOD ? "endpoints" : "podMetricsEndpoints";
        Map<String, ?> namespaces = rule == Rule.WAYPOINT ? Map.of("any", true) : Map.of("matchNames", List.of(NS));
        ObjectMetaBuilder metadata = new ObjectMetaBuilder().withNamespace(NS).withName(rule.name);
        LinkedHashMap<String, Object> spec = new LinkedHashMap<String, Object>();
        LinkedHashMap<String, Object> endpoint = new LinkedHashMap<String, Object>();
        endpoint.put("interval", "30s");
        if (existing != null) {
            ObjectMeta meta = existing.getMetadata();
            Object raw = existing.getAdditionalProperties().get("spec");
            // 同名监控对象可能由 Helm 或其他所有者维护，核对归属后才能继续写入。
            if (meta.getAnnotations().containsKey("meta.helm.sh/release-name")
                    || meta.getOwnerReferences().stream().anyMatch(ref -> !owner.getUid().equals(ref.getUid()))
                    || !(raw instanceof Map<?, ?> old) || !rule.matchesSelector(old.get("selector"))
                    || !(old.get(endpointsKey) instanceof List<?> endpoints) || endpoints.size() != 1
                    || (old.get("namespaceSelector") != null && !Map.of().equals(old.get("namespaceSelector"))
                        && !namespaces.equals(old.get("namespaceSelector")))
                    || !(endpoints.get(0) instanceof Map<?, ?> previous)
                    || !(rule.port.equals(previous.get("port")) || (rule == Rule.INGRESS && "metrics".equals(previous.get("port"))))
                    || !rule.path.equals(previous.get("path") == null ? "/metrics" : previous.get("path"))) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "同名 " + result.getKind() + " " + NS + "/" + rule.name + " 有其他归属或采集配置，请核对");
            }
            metadata = new ObjectMetaBuilder(meta);
            result.getAdditionalProperties().putAll(existing.getAdditionalProperties());
            old.forEach((key, value) -> spec.put(key.toString(), value));
            previous.forEach((key, value) -> endpoint.put(key.toString(), value));
        }
        result.setMetadata(metadata.addToLabels("platform.coding/component", "istio").withOwnerReferences(owner).build());
        endpoint.put("port", rule.port);
        endpoint.put("path", rule.path);
        spec.put("namespaceSelector", namespaces);
        spec.put("selector", rule.selector);
        spec.put(endpointsKey, List.of(endpoint));
        result.setAdditionalProperty("spec", spec);
        return result;
    }
}

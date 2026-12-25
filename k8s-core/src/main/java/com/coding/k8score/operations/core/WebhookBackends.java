package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.ExtensionSourceDTO;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import io.fabric8.kubernetes.api.model.discovery.v1.Endpoint;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointConditions;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.net.URI;
import java.util.*;
import java.util.stream.Collectors;

/** 准入 Webhook 与 CRD 转换 Webhook 共用的单次只读快照。 */
final class WebhookBackends {
    private static final String SERVICE_LABEL = "kubernetes.io/service-name";
    private final Map<String, Backends> byNamespace = new HashMap<>();

    WebhookBackends(KubernetesClient client, Map<String, Set<String>> targets) {
        targets.forEach((ns, names) -> byNamespace.put(ns, read(client, ns, names)));
    }

    /**
     * 后端地址、服务来源和可用状态。
     *
     * @param address Webhook 后端地址
     * @param status 后端可用状态
     * @param serviceSource 后端服务来源
     */
    record Target(String address, String status, ExtensionSourceDTO serviceSource) {}

    static ExtensionSourceDTO source(ObjectMeta metadata) {
        Map<String, String> annotations = metadata.getAnnotations();
        Map<String, String> labels = metadata.getLabels();
        OwnerReference ref = metadata.getOwnerReferences().stream()
                .filter(owner -> Boolean.TRUE.equals(owner.getController())).findFirst().orElse(null);
        String version = ref == null ? null : ref.getApiVersion();
        String group = version != null && version.contains("/") ? version.substring(0, version.indexOf('/')) : null;
        // Tekton 下发的资源可能只有 operand 标签，没有 controller 引用。保留管理方线索，不据此认定仍在运行。
        String manager = labels.get("app.kubernetes.io/managed-by");
        if (manager == null && labels.containsKey("operator.tekton.dev/operand-name")) {
            manager = "Tekton Operator";
        }
        return new ExtensionSourceDTO(annotations.get("meta.helm.sh/release-name"),
                annotations.get("meta.helm.sh/release-namespace"), manager,
                labels.getOrDefault("app.kubernetes.io/part-of", labels.get("app.kubernetes.io/name")),
                ref == null ? null : ref.getKind() + "/" + ref.getName(), group);
    }

    Target service(String namespace, String name, Integer requestedPort) {
        int port = Objects.requireNonNullElse(requestedPort, 443);
        Backends backend = byNamespace.get(namespace);
        Service svc = backend.services() == null ? null : backend.services().get(name);
        return new Target(namespace + "/" + name + ":" + port, backend.status(name, port),
                svc == null ? null : source(svc.getMetadata()));
    }

    static Target url(String url) {
        return new Target(origin(url), "URL", null);
    }

    // 每个相关命名空间最多两次查询。读失败与查不到资源分别处理。
    private static Backends read(KubernetesClient client, String namespace, Set<String> names) {
        Map<String, Service> services = new HashMap<>();
        try {
            for (Service svc : client.services().inNamespace(namespace).list().getItems()) {
                String name = svc.getMetadata().getName();
                if (names.contains(name)) {
                    services.put(name, svc);
                }
            }
        } catch (KubernetesClientException e) {
            return new Backends(null, null);
        }
        if (services.isEmpty()) {
            return new Backends(services, Map.of());
        }
        try {
            List<EndpointSlice> slices = client.discovery().v1().endpointSlices().inNamespace(namespace)
                    .withLabelIn(SERVICE_LABEL, services.keySet().toArray(String[]::new)).list().getItems();
            return new Backends(services, slices.stream().collect(Collectors.groupingBy(
                    slice -> slice.getMetadata().getLabels().get(SERVICE_LABEL))));
        } catch (KubernetesClientException e) {
            return new Backends(services, null);
        }
    }

    /**
     * 用于关联 Webhook 服务及其端点切片的资源集合。
     *
     * @param services 后端服务集合
     * @param slices 服务端点切片集合
     */
    record Backends(Map<String, Service> services, Map<String, List<EndpointSlice>> slices) {
        String status(String name, int port) {
            if (services == null) {
                return "UNKNOWN";
            }
            Service service = services.get(name);
            if (service == null) {
                return "MISSING_SERVICE";
            }
            ServiceSpec spec = service.getSpec();
            if ("ExternalName".equals(spec.getType())) {
                return "EXTERNAL_NAME";
            }
            Optional<ServicePort> match = spec.getPorts().stream().filter(p -> Objects.equals(port, p.getPort())
                    && "TCP".equals(Objects.requireNonNullElse(p.getProtocol(), "TCP"))).findFirst();
            if (match.isEmpty()) {
                return "MISSING_PORT";
            }
            if (slices == null) {
                return "UNKNOWN";
            }
            String portName = Objects.toString(match.get().getName(), "");
            for (EndpointSlice slice : slices.getOrDefault(name, List.of())) {
                if (slice.getPorts().stream().noneMatch(p -> portName.equals(Objects.toString(p.getName(), ""))
                        && p.getPort() != null && "TCP".equals(Objects.requireNonNullElse(p.getProtocol(), "TCP")))) {
                    continue;
                }
                for (Endpoint endpoint : slice.getEndpoints()) {
                    EndpointConditions conditions = endpoint.getConditions();
                    if (!endpoint.getAddresses().isEmpty() && (conditions == null
                            || !Boolean.FALSE.equals(conditions.getReady()))) {
                        return "READY_ENDPOINT";
                    }
                }
            }
            return "NO_ENDPOINT";
        }
    }

    // 任何 URL 都只展示协议、主机和端口。
    static String origin(String url) {
        if (url == null) {
            return "—";
        }
        try {
            URI uri = URI.create(url);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null) {
                return "https://" + uri.getHost() + (uri.getPort() < 0 ? "" : ":" + uri.getPort());
            }
        } catch (IllegalArgumentException ignored) {
            // 不在异常中回显 URL。
        }
        return "—";
    }
}

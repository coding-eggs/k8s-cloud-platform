package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.DraView;
import com.coding.common.models.k8s.dto.DraView.*;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.*;
import java.util.stream.Stream;

/** 仅按已授权 Pod 中的引用读取同一命名空间的 Claim。列表、日志和 YAML 不触发查询。 */
final class DraPodClaims {
    private DraPodClaims() {}

    /**
     * 收集 Pod 关联的动态资源申请。
     *
     * @param client 访问目标集群的客户端
     */
    static List<Claim> read(KubernetesClient client, Pod pod) {
        if (pod == null || pod.getSpec() == null || pod.getMetadata() == null) {
            return List.of();
        }
        ArrayList<DraView.Claim> result = new ArrayList<Claim>();
        PodStatus status = pod.getStatus();
        PodExtendedResourceClaimStatus extended = status == null ? null : status.getExtendedResourceClaimStatus();
        List<Container> containers = Stream.concat(pod.getSpec().getContainers().stream(),
                pod.getSpec().getInitContainers().stream()).toList();
        ArrayList<DraView.Request> requests = new ArrayList<Request>();
        for (Container container : containers) {
            ResourceRequirements resources = container.getResources();
            if (resources == null) {
                continue;
            }
            TreeMap<String, Quantity> amounts = new TreeMap<>(resources.getLimits());
            amounts.putAll(resources.getRequests());
            amounts.forEach((key, amount) -> {
                if (!key.startsWith(DraInventory.PREFIX) || amount.getNumericalAmount().signum() <= 0) {
                    return;
                }
                String request = extended == null ? null : extended.getRequestMappings().stream()
                        .filter(m -> key.equals(m.getResourceName()) && Objects.equals(container.getName(), m.getContainerName()))
                        .map(ContainerExtendedResourceRequest::getRequestName).filter(Objects::nonNull).findFirst().orElse(null);
                requests.add(new Request(container.getName(), key, request, amount.getNumericalAmount().toPlainString()));
            });
        }
        if (!requests.isEmpty() || extended != null) {
            result.add(resolve(client, pod, extended == null ? null : extended.getResourceClaimName(), requests, true));
        }
        // 兼容用户已有的原生引用。自动生成的 Claim 名只从 status 读取，不按 Pod 名称猜测。
        for (PodResourceClaim ref : pod.getSpec().getResourceClaims()) {
            String claimName = ref.getResourceClaimName();
            if (claimName == null && status != null) {
                claimName = status.getResourceClaimStatuses().stream()
                        .filter(item -> Objects.equals(item.getName(), ref.getName()))
                        .map(PodResourceClaimStatus::getResourceClaimName).filter(Objects::nonNull).findFirst().orElse(null);
            }
            ArrayList<DraView.Request> uses = new ArrayList<Request>();
            for (Container container : containers) {
                // 普通容器和初始化容器共用同一份引用名，保留各自的请求名称。
                appendClaimUses(container, ref, uses);
            }
            result.add(resolve(client, pod, claimName, uses, ref.getResourceClaimName() == null));
        }
        return result;
    }

    /** 收集当前容器中指向这一 Pod 资源声明的全部请求。 */
    private static void appendClaimUses(Container container, PodResourceClaim ref, List<Request> uses) {
        if (container.getResources() == null) {
            return;
        }
        for (ResourceClaim use : container.getResources().getClaims()) {
            if (Objects.equals(use.getName(), ref.getName())) {
                uses.add(new Request(container.getName(), ref.getName(), use.getRequest(), null));
            }
        }
    }

    /**
     * 将资源申请的分配结果关联到实际设备。
     *
     * @param client 访问目标集群的客户端
     * @param name 目标名称
     */
    private static Claim resolve(KubernetesClient client, Pod pod, String name, List<Request> uses, boolean generated) {
        ObjectMeta meta = pod.getMetadata();
        String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
        boolean finished = "Succeeded".equals(phase) || "Failed".equals(phase);
        if (name == null || name.isBlank()) {
            return new Claim(null, finished ? "ENDED" : "WAITING", uses, List.of());
        }
        if (meta.getUid() == null || meta.getUid().isBlank() || meta.getName() == null
                || meta.getNamespace() == null || meta.getNamespace().isBlank()) {
            return new Claim(name, "UNVERIFIED", uses, List.of());
        }
        GenericKubernetesResource claim;
        try {
            claim = client.genericKubernetesResources(CLAIMS).inNamespace(meta.getNamespace()).withName(name).get();
        } catch (KubernetesClientException e) {
            return new Claim(name, e.getCode() == 403 ? "FORBIDDEN" : "UNKNOWN", uses, List.of());
        }
        if (claim == null) {
            return new Claim(name, finished ? "ENDED" : "MISSING", uses, List.of());
        }
        ObjectMeta cm = claim.getMetadata();
        if (cm == null || !name.equals(cm.getName()) || !meta.getNamespace().equals(cm.getNamespace())) {
            return new Claim(name, "UNVERIFIED", uses, List.of());
        }
        List<OwnerReference> owners = cm.getOwnerReferences().stream().filter(o -> "Pod".equals(o.getKind())).toList();
        boolean owned = owners.stream().anyMatch(o -> "v1".equals(o.getApiVersion())
                && meta.getUid().equals(o.getUid()) && meta.getName().equals(o.getName()));
        List<Map<?, ?>> consumers = entries(claim.get("status", "reservedFor"));
        boolean reserved = consumers.stream().anyMatch(r -> "pods".equals(r.get("resource"))
                && Objects.toString(r.get("apiGroup"), "").isEmpty()
                && meta.getUid().equals(r.get("uid")) && meta.getName().equals(r.get("name")));
        if (generated && ((!owners.isEmpty() && !owned) || (!owned && !reserved))) {
            return new Claim(name, "UNVERIFIED", uses, List.of());
        }
        if (cm.getDeletionTimestamp() != null) {
            return new Claim(name, "DELETING", uses, List.of());
        }
        if (claim.get("status", "allocation") == null) {
            return new Claim(name, "PENDING", uses, List.of());
        }
        if (!reserved) {
            return new Claim(name, "NOT_RESERVED", uses, List.of());
        }
        ArrayList<DraView.Allocation> devices = new ArrayList<Allocation>();
        for (Map<?, ?> d : entries(claim.get("status", "allocation", "devices", "results"))) {
            if (d.get("driver") instanceof String driver && d.get("pool") instanceof String pool
                    && d.get("device") instanceof String device && d.get("request") instanceof String request) {
                devices.add(new Allocation(request, driver, pool, device));
            }
        }
        return new Claim(name, devices.isEmpty() ? "UNKNOWN" : "ALLOCATED", uses, devices);
    }

    private static final CustomResourceDefinitionContext CLAIMS =
            new CustomResourceDefinitionContext.Builder()
                    .withGroup("resource.k8s.io").withVersion("v1").withKind("ResourceClaim")
                    .withPlural("resourceclaims").withScope("Namespaced").build();

    private static List<Map<?, ?>> entries(Object value) {
        List<Map<?, ?>> result = new ArrayList<>();
        if (!(value instanceof List<?> list)) {
            return result;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                result.add(map);
            }
        }
        return result;
    }
}

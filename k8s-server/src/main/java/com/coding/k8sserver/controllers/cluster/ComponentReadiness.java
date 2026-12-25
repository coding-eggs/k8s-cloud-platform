package com.coding.k8sserver.controllers.cluster;

import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apps.ControllerRevision;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatus;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 仅在含 DaemonSet 的组件遇到已有离线节点时接替 Helm 的资源等待。
 * Helm 仍负责执行 Hook。验收使用指定 revision 的实际清单，不能只看组件列表的一个探测对象。
 */
@Slf4j
final class ComponentReadiness implements HelmRunner.ComponentWait {
    private static final Pattern DAEMON = Pattern.compile("(?m)^kind:\\s*['\"]?DaemonSet['\"]?\\s*(?:#.*)?$");
    private static final Set<String> TRACKED = Set.of("DaemonSet", "Deployment", "StatefulSet", "ReplicaSet",
            "ReplicationController", "Pod", "PersistentVolumeClaim", "Service", "CustomResourceDefinition",
            "Prometheus", "Alertmanager", "PrometheusAgent", "ThanosRuler", "GPUCluster", "ClusterPolicy");
    private final KubernetesClient client;
    private final String namespace;
    private final Map<String, String> offline;

    private ComponentReadiness(KubernetesClient client, String namespace, Map<String, String> offline) {
        this.client = client;
        this.namespace = namespace;
        this.offline = offline;
    }

    static ComponentReadiness prepare(KubernetesClient client, String namespace, String rendered) {
        if (!DAEMON.matcher(rendered).find()) {
            return null;
        }
        try {
            Map<String, String> offline = DaemonSetReadiness.offlineNodes(client.nodes().list().getItems());
            return offline.isEmpty() ? null : new ComponentReadiness(client, namespace, offline);
        } catch (RuntimeException e) {
            log.warn("无法确认离线节点，保留 Helm 默认等待策略。{}", e.getMessage());
            return null;
        }
    }

    /** 等待组件工作负载满足就绪条件，处理超时和失败状态。 */
    @Override
    public HelmResult await(String manifest, Duration limit) {
        // Helm 的 stderr 可能在首个 YAML 文档前带有警告。
        int firstDoc = manifest.indexOf("\n---\n");
        if (firstDoc >= 0 && !manifest.startsWith("---") && !manifest.substring(0, firstDoc).contains("apiVersion:")) {
            manifest = manifest.substring(firstDoc + 1);
        }
        List<GenericKubernetesResource> resources = ManifestApplier.parse(manifest).stream()
                .filter(r -> TRACKED.contains(r.getKind()))
                .filter(r -> r.getMetadata().getAnnotations() == null
                        || !r.getMetadata().getAnnotations().containsKey("helm.sh/hook")).toList();
        if (resources.isEmpty()) {
            return new HelmResult(false, -1, "发布清单中未找到可核验的工作负载");
        }
        long end = System.nanoTime() + limit.toNanos();
        while (true) {
            TreeSet<String> ignored = new TreeSet<String>();
            Snapshot snapshot = new Snapshot();
            String waiting = null;
            for (GenericKubernetesResource resource : resources) {
                String ns = resource.getMetadata().getNamespace();
                if (ns == null || ns.isBlank()) {
                    ns = namespace;
                }
                String name = resource.getMetadata().getName();
                String reason;
                try {
                    reason = snapshot.check(resource, ns, name, ignored);
                } catch (KubernetesClientException e) {
                    if (e.getCode() == 403) {
                        return new HelmResult(false, -1, "无权读取 " + resource.getKind() + "/" + name);
                    }
                    reason = "暂时无法读取状态，错误码 " + e.getCode();
                }
                if (reason != null) {
                    waiting = resource.getKind() + " " + ns + "/" + name + " " + reason;
                    break;
                }
            }
            if (waiting == null) {
                String note = ignored.isEmpty() ? "" : "节点 " + String.join("、", ignored)
                        + " 在操作前已离线，相关节点服务仍不可用。节点恢复后会自动继续部署，请查看节点覆盖情况。";
                return new HelmResult(true, 0, note);
            }
            long remaining = end - System.nanoTime();
            if (remaining <= 0) {
                return new HelmResult(false, -1, "等待组件就绪超时。" + waiting);
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.SECONDS.toNanos(5)));
            } catch (InterruptedException e) {
                // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
                Thread.currentThread().interrupt();
                return new HelmResult(false, -1, "组件就绪检查已中断");
            }
        }
    }

    // 每轮重新获取节点和 Pod，避免把本次操作期间新发生的故障当成已有离线。
    /** 同一轮就绪检查使用的节点、Pod 和修订版本信息。 */
    private final class Snapshot {
        private List<Node> nodes;
        private final Map<String, List<Pod>> pods = new HashMap<>();
        private final Map<String, List<ControllerRevision>> revisions = new HashMap<>();

        private List<Node> nodes() {
            if (nodes == null) {
                nodes = client.nodes().list().getItems();
            }
            return nodes;
        }

        /**
         * 检查当前组件快照是否满足就绪条件。
         *
         * @param name 目标名称
         */
        String check(GenericKubernetesResource resource, String ns, String name, Set<String> ignored) {
            if ("DaemonSet".equals(resource.getKind())) {
                DaemonSet ds = client.apps().daemonSets().inNamespace(ns).withName(name).get();
                DaemonSetReadiness.Result result = DaemonSetReadiness.check(ds, offline, this::nodes,
                        () -> pods.computeIfAbsent(ns, key -> client.pods().inNamespace(key).list().getItems()),
                        () -> revisions.computeIfAbsent(ns, key -> client.apps().controllerRevisions()
                                .inNamespace(key).list().getItems()));
                if (result.waiting() != null) {
                    return result.waiting();
                }
                ignored.addAll(result.offline());
                return null;
            }
            boolean ready = switch (resource.getKind()) {
                case "Deployment" -> {
                    Deployment d = client.apps().deployments().inNamespace(ns).withName(name).get();
                    if (d == null || d.getStatus() == null || d.getMetadata().getDeletionTimestamp() != null) {
                        yield false;
                    }
                    DeploymentStatus s = d.getStatus();
                    ComponentReplicas replicas = ComponentReplicas.read(d);
                    int desired = replicas.desired();
                    yield observed(d.getMetadata().getGeneration(), s.getObservedGeneration())
                            && replicas.pending() == null && replicas.ready() == desired
                            && count(s.getReplicas()) == desired && count(s.getAvailableReplicas()) == desired;
                }
                case "StatefulSet" -> {
                    StatefulSet sts = client.apps().statefulSets().inNamespace(ns).withName(name).get();
                    if (sts == null || sts.getStatus() == null || sts.getMetadata().getDeletionTimestamp() != null) {
                        yield false;
                    }
                    ComponentReplicas replicas = ComponentReplicas.read(sts);
                    yield observed(sts.getMetadata().getGeneration(), sts.getStatus().getObservedGeneration())
                            && replicas.pending() == null && Objects.equals(replicas.ready(), replicas.desired());
                }
                case "PersistentVolumeClaim" -> {
                    PersistentVolumeClaim pvc = client.persistentVolumeClaims().inNamespace(ns).withName(name).get();
                    yield pvc != null && pvc.getStatus() != null && "Bound".equals(pvc.getStatus().getPhase());
                }
                case "Service" -> {
                    Service svc = client.services().inNamespace(ns).withName(name).get();
                    if (svc == null || svc.getSpec() == null) {
                        yield false;
                    }
                    ServiceSpec spec = svc.getSpec();
                    yield "ExternalName".equals(spec.getType()) || (spec.getClusterIP() != null && !spec.getClusterIP().isBlank()
                            && (!"LoadBalancer".equals(spec.getType()) || !spec.getExternalIPs().isEmpty()
                            || svc.getStatus() != null && svc.getStatus().getLoadBalancer() != null
                            && !svc.getStatus().getLoadBalancer().getIngress().isEmpty()));
                }
                case "Pod" -> client.pods().inNamespace(ns).withName(name).isReady();
                case "ReplicaSet" -> client.apps().replicaSets().inNamespace(ns).withName(name).isReady();
                case "ReplicationController" -> client.replicationControllers().inNamespace(ns).withName(name).isReady();
                case "CustomResourceDefinition" -> {
                    CustomResourceDefinition crd =
                            client.apiextensions().v1().customResourceDefinitions().withName(name).get();
                    yield crd != null && crd.getStatus() != null && crd.getStatus().getConditions().stream()
                            .anyMatch(c -> "Established".equals(c.getType()) && "True".equals(c.getStatus()));
                }
                default -> operatorReady(resource, ns, name);
            };
            return ready ? null : "尚未就绪";
        }
    }

    /**
     * 核对 Operator 的工作负载是否达到就绪条件。
     *
     * @param name 目标名称
     */
    private boolean operatorReady(GenericKubernetesResource resource, String ns, String name) {
        String kind = resource.getKind();
        String[] version = resource.getApiVersion().split("/", 2);
        boolean gpu = "GPUCluster".equals(kind) || "ClusterPolicy".equals(kind);
        String plural = switch (kind) {
            case "Prometheus" -> "prometheuses";
            case "ClusterPolicy" -> "clusterpolicies";
            default -> kind.toLowerCase(Locale.ROOT) + "s";
        };
        CustomResourceDefinitionContext type = new CustomResourceDefinitionContext.Builder().withGroup(version[0]).withVersion(version[1])
                .withKind(kind).withPlural(plural).withScope(gpu ? "Cluster" : "Namespaced").build();
        MixedOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> crs =
                client.genericKubernetesResources(type);
        GenericKubernetesResource live = gpu ? crs.withName(name).get() : crs.inNamespace(ns).withName(name).get();
        if (live == null || live.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        if (gpu && live.get("status", "state") instanceof String state) {
            return "ready".equalsIgnoreCase(state);
        }
        if (!(live.get("status", "conditions") instanceof List<?> conditions)) {
            return false;
        }
        boolean ready = false;
        for (Object item : conditions) {
            if (!(item instanceof Map<?, ?> c)) {
                continue;
            }
            if (!Set.of("Available", "Ready", "Reconciled").contains(c.get("type"))) {
                continue;
            }
            if (!"True".equals(c.get("status"))) {
                return false;
            }
            if (c.get("observedGeneration") instanceof Number g
                    && !observed(live.getMetadata().getGeneration(), g.longValue())) {
                return false;
            }
            if (!"Reconciled".equals(c.get("type"))) {
                ready = true;
            }
        }
        return ready;
    }

    private static boolean observed(Long generation, Long observed) {
        return generation != null && observed != null && observed >= generation;
    }

    private static int count(Integer value) {
        return value == null ? 0 : value;
    }
}

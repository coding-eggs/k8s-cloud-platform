package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO.PodImpact;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO.Workload;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudget;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudgetStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 一次只读预览内缓存控制器和预算，避免跨请求复用集群状态。 */
final class DrainImpact {
    private final KubernetesClient client;
    private final Map<String, Owner> owners = new HashMap<>();
    private final Map<String, Budgets> budgets = new HashMap<>();
    private record Owner(String name, Integer ready, String note) {}
    private static final class Group {
        final List<PodImpact> pods = new ArrayList<>();
        int ready;
    }
    private record GroupKey(String namespace, Owner owner) {}

    DrainImpact(KubernetesClient client) {
        this.client = client;
    }

    NodeDrainPreviewDTO preview(List<Pod> pods, boolean allowEmptyDir, boolean force) {
        String observed = Instant.now().toString();
        LinkedHashMap<GroupKey, Group> groups = new LinkedHashMap<GroupKey, Group>();
        for (Pod pod : pods) {
            String ns = pod.getMetadata().getNamespace();
            Owner owner = owner(ns, controller(pod));
            Group group = groups.computeIfAbsent(new GroupKey(ns, owner), key -> new Group());
            String skip = skipReason(pod, allowEmptyDir);
            BudgetAssessment budget = skip == null ? budgets.computeIfAbsent(ns, this::loadBudgets).evaluate(pod)
                    : new BudgetAssessment("跳过", "SKIP");
            String action = budget.action();
            if ("PDB_BLOCK".equals(action) && force) {
                action = "FORCE_DELETE";
            }
            group.pods.add(new PodImpact(pod.getMetadata().getName(), emptyDir(pod), skip, budget.description(), action));
            if (skip == null && ready(pod)) {
                group.ready++;
            }
        }
        List<Workload> workloads = new ArrayList<>();
        groups.forEach((key, group) -> {
            Owner owner = key.owner();
            workloads.add(new Workload(key.namespace(), owner.name(), owner.ready(), group.ready,
                    owner.note(), group.pods));
        });
        return new NodeDrainPreviewDTO(observed, workloads);
    }

    private Owner owner(String ns, OwnerReference ref) {
        if (ref == null) {
            return new Owner("无控制器", null, "无控制器就绪副本数");
        }
        String key = ns + "/" + ref.getKind() + "/" + ref.getName() + "/" + ref.getUid();
        Owner cached = owners.get(key);
        if (cached != null) {
            return cached;
        }
        String name = ref.getKind() + "/" + ref.getName();
        Owner resolved;
        try {
            resolved = switch (ref.getKind()) {
                case "ReplicaSet" -> {
                    ReplicaSet rs = client.apps().replicaSets().inNamespace(ns).withName(ref.getName()).get();
                    verifyIdentity(rs, ref);
                    OwnerReference parent = controller(rs);
                    yield parent != null && "Deployment".equals(parent.getKind()) ? owner(ns, parent)
                            : new Owner(name, rs.getStatus() == null ? null : rs.getStatus().getReadyReplicas(), null);
                }
                case "Deployment" -> {
                    Deployment d = client.apps().deployments().inNamespace(ns).withName(ref.getName()).get();
                    verifyIdentity(d, ref);
                    yield new Owner(name, d.getStatus() == null ? null : d.getStatus().getReadyReplicas(), null);
                }
                case "StatefulSet" -> {
                    StatefulSet s = client.apps().statefulSets().inNamespace(ns).withName(ref.getName()).get();
                    verifyIdentity(s, ref);
                    yield new Owner(name, s.getStatus() == null ? null : s.getStatus().getReadyReplicas(), null);
                }
                default -> new Owner(name, null, "此控制器不提供工作负载就绪副本统计");
            };
        } catch (KubernetesClientException | IllegalStateException ex) {
            resolved = new Owner(name, null, "控制器读取失败：" + ex.getMessage());
        }
        owners.put(key, resolved);
        return resolved;
    }

    private static void verifyIdentity(HasMetadata owner, OwnerReference ref) {
        if (owner == null || !Objects.equals(owner.getMetadata().getUid(), ref.getUid())) {
            throw new IllegalStateException("控制器已删除或重建");
        }
    }

    private static OwnerReference controller(HasMetadata obj) {
        return obj.getMetadata().getOwnerReferences().stream()
                .filter(ref -> Boolean.TRUE.equals(ref.getController())).findFirst().orElse(null);
    }

    static String skipReason(Pod pod, boolean allowEmptyDir) {
        if (pod.getMetadata().getAnnotations().containsKey("kubernetes.io/config.mirror")
                || pod.getMetadata().getAnnotations().containsKey("kubernetes.io/mirror")) {
            return "镜像 Pod";
        }
        if (controller(pod) == null) {
            return "无控制器 Pod";
        }
        if ("DaemonSet".equals(controller(pod).getKind())) {
            return "DaemonSet";
        }
        if (!allowEmptyDir && emptyDir(pod)) {
            return "含 emptyDir 临时数据";
        }
        return null;
    }

    static boolean emptyDir(Pod pod) {
        return pod.getSpec() != null && pod.getSpec().getVolumes().stream().anyMatch(v -> v.getEmptyDir() != null);
    }

    static boolean ready(Pod pod) {
        return pod.getMetadata().getDeletionTimestamp() == null && pod.getStatus() != null
                && pod.getStatus().getConditions().stream().anyMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()));
    }

    private Budgets loadBudgets(String ns) {
        try {
            return new Budgets(client.policy().v1().podDisruptionBudget().inNamespace(ns).list().getItems());
        } catch (KubernetesClientException ex) {
            Budgets result = new Budgets(List.of());
            result.failure = "未知：预算读取失败（HTTP " + ex.getCode() + "）";
            return result;
        }
    }

    record BudgetAssessment(String description, String action) {}

    static final class Budgets {
        private final List<PodDisruptionBudget> items;
        private final Map<String,Integer> remaining = new HashMap<>();
        private String failure;
        Budgets(List<PodDisruptionBudget> items) {
            this.items = items;
        }

        BudgetAssessment evaluate(Pod pod) {
            if (failure != null) {
                return new BudgetAssessment(failure, "UNKNOWN");
            }
            List<PodDisruptionBudget> matches = items.stream().filter(b -> b.getSpec() != null
                    && matches(b.getSpec().getSelector(), pod.getMetadata().getLabels())).toList();
            if (matches.isEmpty()) {
                return new BudgetAssessment("无匹配预算", "EVICT");
            }
            if (matches.size() > 1) {
                return new BudgetAssessment("阻断：多个预算同时匹配", "BLOCKED");
            }
            PodDisruptionBudget b = matches.getFirst();
            String name = b.getMetadata().getName();
            PodDisruptionBudgetStatus s = b.getStatus();
            if (s == null || s.getDisruptionsAllowed() == null
                    || !Objects.equals(s.getObservedGeneration(), b.getMetadata().getGeneration())) {
                return new BudgetAssessment(name + "：未知，等待预算状态更新", "UNKNOWN");
            }
            String phase = pod.getStatus() == null ? null : pod.getStatus().getPhase();
            if (pod.getMetadata().getDeletionTimestamp() != null || "Pending".equals(phase)
                    || "Succeeded".equals(phase) || "Failed".equals(phase)) {
                return new BudgetAssessment(name + "：允许（无需消耗预算）", "EVICT");
            }
            if (!ready(pod) && ("AlwaysAllow".equals(b.getSpec().getUnhealthyPodEvictionPolicy())
                    || s.getCurrentHealthy() != null && s.getDesiredHealthy() != null
                    && s.getDesiredHealthy() > 0 && s.getCurrentHealthy() >= s.getDesiredHealthy())) {
                return new BudgetAssessment(name + "：允许（未就绪 Pod）", "EVICT");
            }
            int count = remaining.getOrDefault(name, s.getDisruptionsAllowed());
            if (count <= 0) {
                return new BudgetAssessment(name + "：预计阻断", "PDB_BLOCK");
            }
            remaining.put(name, count - 1);
            return new BudgetAssessment(name + "：预计允许", "EVICT");
        }

        private static boolean matches(LabelSelector selector, Map<String,String> labels) {
            if (selector == null || !labels.entrySet().containsAll(selector.getMatchLabels().entrySet())) {
                return false;
            }
            return selector.getMatchExpressions().stream().allMatch(r -> switch (r.getOperator()) {
                case "In" -> labels.containsKey(r.getKey()) && r.getValues().contains(labels.get(r.getKey()));
                case "NotIn" -> !labels.containsKey(r.getKey()) || !r.getValues().contains(labels.get(r.getKey()));
                case "Exists" -> labels.containsKey(r.getKey());
                case "DoesNotExist" -> !labels.containsKey(r.getKey());
                default -> false;
            });
        }
    }
}

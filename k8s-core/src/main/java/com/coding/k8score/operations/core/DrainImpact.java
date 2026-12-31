package com.coding.k8score.operations.core;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO.PodImpact;
import com.coding.common.models.k8s.dto.NodeDrainPreviewDTO.Workload;
import com.coding.k8score.util.KubernetesRejection;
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
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 一次只读预览内缓存控制器和预算，避免跨请求复用集群状态。 */
@Slf4j
final class DrainImpact {
    private static final String OWNER_REPLACED = "控制器已删除或重建";
    private final KubernetesClient client;
    private final Map<String, Owner> owners = new HashMap<>();
    private final Map<String, Budgets> budgets = new HashMap<>();
    /**
     * 驱逐预览所需的上级工作负载及其就绪信息。
     *
     * @param name 上级工作负载名称
     * @param ready 已就绪副本数
     * @param note 就绪情况的补充说明
     */
    private record Owner(String name, Integer ready, String note) {}
    /** 同组 Pod 与就绪数量的统计。 */
    private static final class Group {
        final List<PodImpact> pods = new ArrayList<>();
        int ready;
    }
    /**
     * 按命名空间和所属工作负载归并 Pod 的键。
     *
     * @param namespace 命名空间名称
     * @param owner 用于分组的上级工作负载
     */
    private record GroupKey(String namespace, Owner owner) {}

    DrainImpact(KubernetesClient client) {
        this.client = client;
    }

    /** 按工作负载汇总待驱逐的 Pod 及预算限制。 */
    NodeDrainPreviewDTO preview(List<Pod> pods, EnumSet<DrainOption> options) {
        String observed = Instant.now().toString();
        LinkedHashMap<GroupKey, Group> groups = new LinkedHashMap<GroupKey, Group>();
        for (Pod pod : pods) {
            String ns = pod.getMetadata().getNamespace();
            // 从 Pod 的控制器引用追溯工作负载，Deployment 下的不同副本集按上层对象汇总。
            Owner owner = owner(ns, controller(pod));
            Group group = groups.computeIfAbsent(new GroupKey(ns, owner), key -> new Group());
            String skip = skipReason(pod, options);
            // 跳过的 Pod 不参与预算计算，其余 Pod 复用各自命名空间的预算查询结果。
            BudgetAssessment budget = skip == null ? budgets.computeIfAbsent(ns, this::loadBudgets).evaluate(pod)
                    : new BudgetAssessment("跳过", "SKIP");
            String action = budget.action();
            // 强制模式仅将预算阻断改为强制删除，原有跳过条件仍然生效。
            if ("PDB_BLOCK".equals(action) && options.contains(DrainOption.FORCE_ON_PDB)) {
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

    /** 识别 Pod 的所属工作负载和就绪信息。 */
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
            // 控制器已更换或不可读时副本数保持未知，避免误判为零副本。
            log.warn("驱逐预检未能确认控制器状态", FailureDiagnostics.diagnostic(ex));
            resolved = new Owner(name, null, ownerFailure(ex));
        }
        owners.put(key, resolved);
        return resolved;
    }

    private static String ownerFailure(RuntimeException failure) {
        if (failure instanceof KubernetesClientException rejection) {
            if (rejection.getCode() == 403) {
                return "控制器读取被拒绝（HTTP 403），请检查访问权限";
            }
            return "控制器读取失败，" + KubernetesRejection.from(rejection).message();
        }
        return OWNER_REPLACED.equals(failure.getMessage()) ? OWNER_REPLACED : "无法读取控制器，就绪副本数未知";
    }

    private static void verifyIdentity(HasMetadata owner, OwnerReference ref) {
        if (owner == null || !Objects.equals(owner.getMetadata().getUid(), ref.getUid())) {
            throw new IllegalStateException(OWNER_REPLACED);
        }
    }

    private static OwnerReference controller(HasMetadata obj) {
        return obj.getMetadata().getOwnerReferences().stream()
                .filter(ref -> Boolean.TRUE.equals(ref.getController())).findFirst().orElse(null);
    }

    static String skipReason(Pod pod, EnumSet<DrainOption> options) {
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
        if (!options.contains(DrainOption.ALLOW_EMPTY_DIR) && emptyDir(pod)) {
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

    /**
     * 中断预算对本次驱逐的约束和处理建议。
     *
     * @param description 驱逐预算影响说明
     * @param action 建议采取的操作
     */
    record BudgetAssessment(String description, String action) {}

    /** 记录中断预算的剩余额度及读取失败信息。 */
    static final class Budgets {
        private final List<PodDisruptionBudget> items;
        private final Map<String,Integer> remaining = new HashMap<>();
        private String failure;
        Budgets(List<PodDisruptionBudget> items) {
            this.items = items;
        }

        /** 核对匹配的中断预算，判断当前 Pod 的驱逐限制。 */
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

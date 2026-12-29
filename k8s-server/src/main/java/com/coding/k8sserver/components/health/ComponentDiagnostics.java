package com.coding.k8sserver.components.health;

import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import io.fabric8.kubernetes.api.model.ContainerState;
import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.k8s.dto.ComponentHealth.Issue;
import com.coding.common.models.k8s.dto.ComponentHealth.Target;
import com.coding.common.models.k8s.dto.ComponentHealth.Workload;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeCondition;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 一次管理员请求一个实例。工作负载按命名空间和类型批量读取，仅异常时按控制器 UID 追查 Pod。 */
@Slf4j
@RequiredArgsConstructor
public final class ComponentDiagnostics {
    private final KubernetesClient client;
    /**
     * 诊断对象所在的命名空间及资源种类。
     *
     * @param namespace 命名空间名称
     * @param kind 组件工作负载类型
     */
    private record Scope(String namespace, String kind) {}
    private final Map<Scope, Optional<List<? extends HasMetadata>>> workloads = new HashMap<>();
    private final Map<String, List<Pod>> pods = new HashMap<>();
    private final Map<String, List<ReplicaSet>> sets = new HashMap<>();
    private Map<String, String> nodeIssues;

    /**
     * 对未提供副本数的目标读取实时状态，已有快照时按快照诊断异常。
     *
     * @param t 通过探测范围校验的工作负载目标
     * @return 目标诊断结果，无法读取状态时报告未知原因
     */
    public ComponentHealth inspect(Target t) {
        try {
            if (t.ready() == null && t.desired() == null) {
                // 未提供快照时允许按名称前缀展开多个目标。
                return live(t);
            }
            // 调用方带有副本快照，先核对控制器当前状态，再按归属定位异常 Pod。
            return new ComponentHealth(t.code(), diagnose(t, controller(t)));
        } catch (RuntimeException e) {
            log.warn("无法诊断组件 {}/{}，异常类型={}", t.namespace(), t.name(), e.getClass().getSimpleName());
            return new ComponentHealth(t.code(), List.of(new Issue("UNKNOWN", "无法读取副本状态，请重新探测。")));
        }
    }

    /** 同一请求内按命名空间和类型复用列表，匹配的资源按名称排序。 */
    private ComponentHealth live(Target t) {
        Scope scope = new Scope(t.namespace(), t.kind());
        // 查询失败也记录在本次请求的缓存中，避免对每个目标重复发起失败的读取。
        Optional<List<? extends HasMetadata>> items = workloads.computeIfAbsent(scope, this::loadWorkloads);
        if (items.isEmpty()) {
            return new ComponentHealth(t.code(), List.of(new Issue("UNKNOWN", "无法读取工作负载列表，请重新探测。")));
        }
        boolean prefix = t.name().endsWith("*");
        String name = prefix ? t.name().substring(0, t.name().length() - 1) : t.name();
        // 展开通配目标后按实际资源名生成逐项诊断，保留确定的返回顺序。
        List<Workload> matches = items.get().stream()
                .filter(w -> prefix ? w.getMetadata().getName().startsWith(name)
                        : name.equals(w.getMetadata().getName()))
                .sorted(Comparator.comparing(w -> w.getMetadata().getName()))
                .map(w -> details(t, w)).toList();
        return new ComponentHealth(t.code(), List.of(), matches);
    }

    private Optional<List<? extends HasMetadata>> loadWorkloads(Scope scope) {
        try {
            AppsAPIGroupDSL apps = client.apps();
            return Optional.of(switch (scope.kind()) {
                case "daemonset" -> apps.daemonSets().inNamespace(scope.namespace()).list().getItems();
                case "deployment" -> apps.deployments().inNamespace(scope.namespace()).list().getItems();
                case "statefulset" -> apps.statefulSets().inNamespace(scope.namespace()).list().getItems();
                default -> throw new IllegalArgumentException("不支持的工作负载类型");
            });
        } catch (RuntimeException e) {
            log.warn("读取组件工作负载列表失败 {}/{}，异常类型={}", scope.namespace(), scope.kind(), e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 副本不足时追查原因，期望副本为零时仅追查非 DaemonSet 目标。滚动更新信息单独保留。 */
    private Workload details(Target t, HasMetadata obj) {
        ObjectMeta meta = obj.getMetadata();
        // 安装等待和实时诊断沿用同一套期望副本数与更新进度规则。
        ComponentReplicas live = ComponentReplicas.read(obj);
        ArrayList<Issue> issues = new ArrayList<Issue>();
        if (live.ready() == null || live.desired() == null) {
            issues.add(new Issue("UNKNOWN", "控制器尚未上报副本状态。"));
        } else if (live.ready() < live.desired() || live.desired() == 0 && !"daemonset".equals(t.kind())) {
            Target current =
                    new Target(t.code(), t.namespace(), t.kind(), meta.getName(), live.ready(), live.desired());
            try {
                // 直接使用这次列表中的控制器 UID 和副本数，避免再次查到不同版本。
                Controller workload = new Controller(meta.getUid(), live.ready(), live.desired(), live.desired());
                issues.addAll(diagnose(current, workload));
            } catch (RuntimeException e) {
                log.warn("无法诊断组件 {}/{}，异常类型={}", t.namespace(), meta.getName(), e.getClass().getSimpleName());
                issues.add(new Issue("UNKNOWN", "无法读取副本详情，请重新探测。"));
            }
        }
        if (meta.getDeletionTimestamp() != null) {
            issues.add(new Issue("PENDING", "工作负载正在删除。"));
        } else if (live.pending() != null) {
            issues.add(new Issue("PENDING", live.pending()));
        }
        return new Workload(meta.getName(), t.namespace(), t.kind(), live.ready(), live.desired(), List.copyOf(issues));
    }

    /**
     * 控制器身份及期望与就绪副本的观测信息。
     *
     * @param uid 控制器 UID
     * @param ready 已就绪副本数
     * @param desired 观测到的期望副本数
     * @param configured 配置的副本数
     */
    private record Controller(String uid, Integer ready, Integer desired, Integer configured) {}

    private Controller controller(Target t) {
        return switch (t.kind()) {
            case "daemonset" -> {
                DaemonSet ds = client.apps().daemonSets().inNamespace(t.namespace()).withName(t.name()).get();
                yield ds == null || ds.getStatus() == null ? null : new Controller(ds.getMetadata().getUid(),
                        ds.getStatus().getNumberReady(), ds.getStatus().getDesiredNumberScheduled(), null);
            }
            case "deployment" -> {
                Deployment d = client.apps().deployments().inNamespace(t.namespace()).withName(t.name()).get();
                yield d == null || d.getStatus() == null ? null : new Controller(d.getMetadata().getUid(),
                        d.getStatus().getReadyReplicas(), GpuOperatorPolicy.CODE.equals(t.code())
                                ? d.getSpec().getReplicas() : d.getStatus().getReplicas(), d.getSpec().getReplicas());
            }
            case "statefulset" -> {
                StatefulSet s = client.apps().statefulSets().inNamespace(t.namespace()).withName(t.name()).get();
                yield s == null || s.getStatus() == null ? null : new Controller(s.getMetadata().getUid(),
                        s.getStatus().getReadyReplicas(), s.getStatus().getReplicas(), s.getSpec().getReplicas());
            }
            default -> null;
        };
    }

    /** 按控制器 UID 筛选异常 Pod，并把同一原因影响的副本合并为一条提示。 */
    private List<Issue> diagnose(Target t, Controller workload) {
        // 组件列表有短期缓存，不能把最新的 Pod 故障强行解释成上一次的数量差异。
        if (workload == null || workload.uid() == null
                || !t.ready().equals(Objects.requireNonNullElse(workload.ready(), 0))
                || !t.desired().equals(Objects.requireNonNullElse(workload.desired(), 0))) {
            return List.of(new Issue("STALE", "工作负载状态已变化，请重新探测。"));
        }
        if (t.desired() == 0 && "daemonset".equals(t.kind())) {
            return List.of(new Issue("CONFIG", "没有符合部署条件的节点，请检查节点选择器和污点。"));
        }
        if (Integer.valueOf(0).equals(workload.configured())) {
            return List.of(new Issue("CONFIG", "副本数已设为 0，组件已停止运行。"));
        }

        Set<String> owners = Set.of(workload.uid());
        ArrayList<Issue> issues = new ArrayList<Issue>();
        if ("deployment".equals(t.kind())) {
            // Deployment 间接管理 Pod，先找到仍归该控制器所有的 ReplicaSet。
            List<ReplicaSet> replicas = sets.computeIfAbsent(t.namespace(), ns ->
                    client.apps().replicaSets().inNamespace(ns).list().getItems()).stream()
                    .filter(rs -> ownedBy(rs, Set.of(workload.uid()))
                            && rs.getMetadata().getDeletionTimestamp() == null)
                    .toList();
            owners = replicas.stream().map(rs -> rs.getMetadata().getUid()).collect(Collectors.toSet());
            if (replicas.stream().anyMatch(ComponentDiagnostics::failedCreation)) {
                issues.add(new Issue("WORKLOAD", "控制器创建 Pod 失败，请检查 ReplicaSet 事件。"));
            }
        }
        LinkedHashMap<Issue, List<String>> failures = new LinkedHashMap<Issue, List<String>>();
        int affected = 0;
        // 一次读取命名空间内的 Pod，按当前控制器或其 ReplicaSet 的 UID 过滤。
        for (Pod p : pods.computeIfAbsent(t.namespace(), ns -> client.pods().inNamespace(ns).list().getItems())) {
            // 统计诊断信息时排除其他工作负载的 Pod 和已开始删除的实例。
            if (!ownedBy(p, owners) || p.getMetadata().getDeletionTimestamp() != null || p.getStatus() == null
                    || "Succeeded".equals(p.getStatus().getPhase()) || "Failed".equals(p.getStatus().getPhase())
                    || condition(p, "Ready", "True")) {
                continue;
            }
            affected++;
            // DaemonSet 的 Pod 尚未绑定时仍可能通过亲和条件锁定唯一目标节点。
            String node = "daemonset".equals(t.kind()) ? DaemonSetReadiness.targetNode(p) : p.getSpec().getNodeName();
            // 优先采用节点故障，其次按调度、容器状态和就绪条件归类。
            failures.computeIfAbsent(reason(p, node), ignored -> new ArrayList<>()).add(p.getMetadata().getName());
        }
        failures.forEach((reason, names) -> {
            String prefix = names.size() == 1 ? "Pod " + names.getFirst() : names.size() + " 个副本";
            issues.add(new Issue(reason.category(), switch (reason.category()) {
                case "OFFLINE", "NODE" -> reason.message() + "，" + names.size() + " 个副本未就绪";
                default -> prefix + " " + reason.message();
            }));
        });
        int missing = t.desired() - t.ready() - affected;
        if (issues.isEmpty() || (affected > 0 && missing > 0)) {
            issues.add(new Issue("UNKNOWN", (affected > 0 ? "另有 " : "")
                    + (missing > 0 ? missing + " 个副本" : "副本") + "尚未就绪，请检查 " + t.name() + " 的工作负载事件。"));
        }
        // 前端先显示两条。同一类有很多节点时，仍优先展示不同类型的问题。
        LinkedHashMap<String, Issue> first = new LinkedHashMap<String, Issue>();
        ArrayList<Issue> rest = new ArrayList<Issue>();
        for (Issue issue : issues) {
            if (first.putIfAbsent(issue.category(), issue) != null) {
                rest.add(issue);
            }
        }
        return Stream.concat(first.values().stream(), rest.stream()).toList();
    }

    private static boolean ownedBy(HasMetadata obj, Set<String> uids) {
        return obj.getMetadata().getOwnerReferences().stream().anyMatch(ref ->
                Boolean.TRUE.equals(ref.getController()) && ref.getUid() != null && uids.contains(ref.getUid()));
    }

    private static boolean failedCreation(ReplicaSet rs) {
        return rs.getStatus() != null && rs.getStatus().getConditions().stream().anyMatch(c ->
                "ReplicaFailure".equals(c.getType()) && "True".equals(c.getStatus())
                        && "FailedCreate".equals(c.getReason()));
    }

    private static boolean condition(Pod p, String type, String status) {
        return p.getStatus().getConditions().stream()
                .anyMatch(c -> type.equals(c.getType()) && status.equals(c.getStatus()));
    }

    /** 提取组件异常的具体原因。 */
    private Issue reason(Pod p, String node) {
        if (node != null && !node.isBlank()) {
            if (nodeIssues == null) {
                // 仅在有目标节点的异常 Pod 首次出现时读取节点列表。
                nodeIssues = loadNodeIssues();
            }
            String state = nodeIssues.get(node);
            if ("OFFLINE".equals(state)) {
                return new Issue("OFFLINE", "节点 " + node + " 离线");
            }
            if ("NODE".equals(state)) {
                return new Issue("NODE", "节点 " + node + " 未就绪");
            }
        }
        if (condition(p, "PodScheduled", "False")) {
            return new Issue("SCHEDULING", "暂时无法调度，请检查节点条件和剩余资源。");
        }
        PodStatus status = p.getStatus();
        // 先检查初始化容器，同一 Pod 只展示第一个可识别的容器故障。
        Optional<String> failure = Stream.concat(status.getInitContainerStatuses().stream(),
                        status.getContainerStatuses().stream())
                .map(ComponentDiagnostics::containerFailure).filter(Objects::nonNull).findFirst();
        if (failure.isPresent()) {
            return new Issue("WORKLOAD", failure.get());
        }
        if (condition(p, "ContainersReady", "False") && "Running".equals(status.getPhase())) {
            return new Issue("PENDING", "正在运行，容器尚未就绪，请检查就绪探针。");
        }
        if ("Pending".equals(status.getPhase())) {
            return new Issue("PENDING", "等待启动，请检查 Pod 事件。");
        }
        return new Issue("UNKNOWN", "尚未就绪，请检查 Pod 事件。");
    }

    /** 识别容器运行失败的状态信息。 */
    private static String containerFailure(ContainerStatus container) {
        ContainerState state = container.getState();
        if (state == null) {
            return null;
        }
        if (state.getTerminated() != null && "OOMKilled".equals(state.getTerminated().getReason())) {
            return "的容器 " + container.getName() + " 因内存不足被终止（OOMKilled）";
        }
        if (state.getTerminated() != null && !Integer.valueOf(0).equals(state.getTerminated().getExitCode())) {
            return "的容器 " + container.getName() + " 异常退出，退出码 " + state.getTerminated().getExitCode();
        }
        if (state.getWaiting() == null || state.getWaiting().getReason() == null) {
            return null;
        }
        String reason = state.getWaiting().getReason();
        String text = switch (reason) {
            case "CrashLoopBackOff" -> container.getLastState() != null
                    && container.getLastState().getTerminated() != null
                    && "OOMKilled".equals(container.getLastState().getTerminated().getReason())
                    ? "上次因内存不足被终止，正在反复重启" : "反复崩溃并重启";
            case "ImagePullBackOff", "ErrImagePull" -> "拉取镜像失败";
            case "InvalidImageName" -> "镜像名称无效";
            case "CreateContainerConfigError" -> "配置错误";
            case "CreateContainerError", "RunContainerError", "StartError" -> "启动失败";
            default -> null;
        };
        return text == null ? null : "的容器 " + container.getName() + " " + text + "（" + reason + "）";
    }

    /** 本次请求只读取一次节点状态，读取异常时保留已识别的节点问题。 */
    private Map<String, String> loadNodeIssues() {
        Map<String, String> result = new HashMap<>();
        try {
            // 没有对应节点问题的 Pod 继续根据调度与容器状态诊断。
            collectNodeIssues(client.nodes().list().getItems(), result);
        } catch (RuntimeException e) {
            log.warn("无法读取节点状态，仅根据 Pod 状态诊断，异常类型={}", e.getClass().getSimpleName());
        }
        return result;
    }

    private static void collectNodeIssues(List<Node> nodes, Map<String, String> result) {
        for (Node node : nodes) {
            String reason = nodeReason(node);
            if (reason != null) {
                result.put(node.getMetadata().getName(), reason);
            }
        }
    }

    /** 失联污点和心跳丢失可判定离线，单纯未就绪保留独立的节点故障类别。 */
    static String nodeReason(Node node) {
        if (node.getSpec() != null && node.getSpec().getTaints().stream()
                .anyMatch(t -> "node.kubernetes.io/unreachable".equals(t.getKey()))) {
            return "OFFLINE";
        }
        if (node.getStatus() == null) {
            return null;
        }
        for (NodeCondition c : node.getStatus().getConditions()) {
            if (!"Ready".equals(c.getType())) {
                continue;
            }
            if ("Unknown".equals(c.getStatus()) && "NodeStatusUnknown".equals(c.getReason())) {
                return "OFFLINE";
            }
            if ("False".equals(c.getStatus())) {
                return "NODE";
            }
        }
        return null;
    }
}

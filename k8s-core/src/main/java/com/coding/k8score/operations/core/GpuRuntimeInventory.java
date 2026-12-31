package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.Controller;
import com.coding.common.models.k8s.dto.NodeDTO;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.VersionInfo;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Observe the running GPU stack without probing installation permissions, CRDs or node metrics. */
public final class GpuRuntimeInventory {
    private GpuRuntimeInventory() {}
    static final String NS = "gpu-operator";
    private static final String RELEASE = "platform-gpu-operator";

    /**
     * 从集群观测 GPU 运行环境。
     *
     * @param client 访问目标集群的客户端
     * @param clusterId 目标集群标识
     * @param listed 已读取的节点清单，传 {@code null} 时跳过逐节点证据收集
     */
    public static GpuOperatorPreflightDTO observe(KubernetesClient client, String clusterId, List<NodeDTO> listed) {
        GpuOperatorPreflightDTO result = new GpuOperatorPreflightDTO();
        collect(result, client, clusterId, listed);
        return result;
    }

    static void collect(GpuOperatorPreflightDTO result, KubernetesClient client, String clusterId, List<NodeDTO> listed) {
        VersionInfo serverVersion = read(result, "get /version", client::getKubernetesVersion);
        if (serverVersion != null) {
            result.setKubernetesVersion(serverVersion.getGitVersion());
        }
        // 跨空间定位 Operator 和节点特征发现组件，读取失败时记录未能核实的范围。
        List<Deployment> deployments = read(result, "list deployments.apps（所有命名空间）",
                () -> client.apps().deployments().inAnyNamespace().list().getItems());
        // 节点级组件还需查看 DaemonSet，不能仅依据控制器 Deployment 判定。
        List<DaemonSet> daemonSets = read(result, "list daemonsets.apps（所有命名空间）",
                () -> client.apps().daemonSets().inAnyNamespace().list().getItems());
        // Pod 清单同时用于识别运行组件和计算各节点已申请的 GPU 量。
        List<Pod> pods = read(result, "list pods（所有命名空间）", () -> client.pods().inAnyNamespace().list().getItems());
        // 仅按 GPU Operator 发布标签查询 Helm 历史，后续使用版本及归属标签判定管理方。
        List<Secret> revisions = read(result, "list secrets（gpu-operator，Helm release）",
                () -> client.secrets().inNamespace(NS).withLabels(Map.of("owner", "helm", "name", RELEASE)).list().getItems());
        // 区分读不到发布记录、确实没有发布和发现外部发布，不能统一视作未安装。
        result.setReleaseOwnership(releaseOwnership(clusterId, revisions));
        // 将 Helm 发布归属与实际工作负载交叉核对，同名外部对象优先视作冲突。
        collectWorkloads(result, deployments, daemonSets, pods);
        if (listed == null) {
            return;
        }
        // 结合本批节点、Pod 和 DaemonSet 补充逐节点证据，未提供节点时跳过。
        GpuNodeEvidence.collectNodes(result, listed, pods, daemonSets);
        if (pods == null) {
            return;
        }
        // 节点和 Pod 清单都可用时才统计已申请量，读取异常不能当成零占用。
        Map<String, Map<String, Long>> allocated = GpuScheduling.allocated(pods);
        for (NodeDTO node : listed) {
            if (node.getGpu() != null) {
                node.getGpu().accountRequests(allocated.getOrDefault(node.getName(), Map.of()));
            }
        }
    }

    static <T> T read(GpuOperatorPreflightDTO result, String scope, Supplier<T> query) {
        try {
            return query.get();
        } catch (KubernetesClientException e) {
            result.getUnknownScopes().add(scope + "（Kubernetes " + e.getCode() + "）");
            return null;
        }
    }

    /** 结合发布记录和资源元数据判断组件由谁管理。 */
    private static String releaseOwnership(String cluster, List<Secret> revisions) {
        if (revisions == null) {
            return "UNKNOWN";
        }
        if (revisions.isEmpty()) {
            return "ABSENT";
        }
        int latest = 0;
        Map<String, String> latestLabels = Map.of();
        for (Secret secret : revisions) {
            ObjectMeta md = secret.getMetadata();
            Map<String, String> labels = md.getLabels();
            String revision = labels.get("version");
            // 发布类型、版本或归属信息不符合预期时，将其视为外部安装。
            if (!"helm.sh/release.v1".equals(secret.getType()) || revision == null
                    || !revision.matches("[1-9][0-9]{0,8}") || !NS.equals(md.getNamespace())
                    || !("sh.helm.release.v1." + RELEASE + ".v" + revision).equals(md.getName())) {
                return "EXTERNAL";
            }
            int version = Integer.parseInt(revision);
            if (version > latest) {
                latest = version;
                latestLabels = labels;
            }
        }
        return "true".equals(latestLabels.get("platform.coding/managed"))
                && NS.equals(latestLabels.get("platform.coding/component"))
                && cluster.equals(latestLabels.get("platform.coding/cluster")) ? "PLATFORM" : "EXTERNAL";
    }

    private static String workloadOwnership(ObjectMeta md, String release) {
        Map<String, String> annotations = md.getAnnotations();
        if (!NS.equals(md.getNamespace()) || !"Helm".equals(md.getLabels().get("app.kubernetes.io/managed-by"))
                || !RELEASE.equals(annotations.get("meta.helm.sh/release-name"))
                || !NS.equals(annotations.get("meta.helm.sh/release-namespace"))) {
            return "EXTERNAL";
        }
        return "ABSENT".equals(release) ? "EXTERNAL" : release;
    }

    /** 发现外部对象时优先判为外部管理。读取不完整时不能确认平台归属或断定资源不存在。 */
    private static String ownership(String a, String b) {
        if ("EXTERNAL".equals(a) || "EXTERNAL".equals(b)) {
            return "EXTERNAL";
        }
        if ("UNKNOWN".equals(a) || "UNKNOWN".equals(b)) {
            return "UNKNOWN";
        }
        if ("PLATFORM".equals(a) || "PLATFORM".equals(b)) {
            return "PLATFORM";
        }
        return "ABSENT";
    }

    /** 从集群工作负载提取 GPU 运行环境的观测信息。 */
    private static void collectWorkloads(GpuOperatorPreflightDTO result, List<Deployment> deployments,
                                         List<DaemonSet> daemonSets, List<Pod> pods) {
        String release = result.getReleaseOwnership();
        String operator = deployments == null ? ownership("UNKNOWN", release) : release;
        String nfd = deployments == null || daemonSets == null ? "UNKNOWN" : "ABSENT";
        for (Deployment deployment : orEmpty(deployments)) {
            ObjectMeta md = deployment.getMetadata();
            PodTemplateSpec template = deployment.getSpec() == null ? null : deployment.getSpec().getTemplate();
            List<Container> containers = containers(template);
            Optional<Container> controller = containers.stream().filter(c -> imageIs(c, "gpu-operator")).findFirst();
            if (controller.isPresent() || (NS.equals(md.getNamespace()) && NS.equals(md.getName()))
                    || NS.equals(md.getLabels().get("app.kubernetes.io/name")) && NS.equals(md.getName())) {
                // 同名控制器缺少预期的 Operator 镜像时视为外部对象。
                String detected = workloadOwnership(md, release);
                String owner = controller.isEmpty() ? "EXTERNAL" : detected;
                result.getControllers().add(controller(deployment, controller.map(Container::getImage).orElse(null), owner));
                operator = ownership(operator, owner);
            }
            if (isNfd(containers, md)) {
                // 合并两类工作负载的发现结果，平台内置 NFD 与外部 NFD 可同时存在。
                nfd = recordNfd(result, "Deployment", md, release, nfd);
            }
            if (isDraDriver(containers) && !managedDra(md,release)) {
                result.getStandalonePlugins().add("Deployment " + key(md));
            }
        }
        result.setOperatorOwnership(operator);
        Set<String> knownPluginControllers = new HashSet<>();
        for (DaemonSet ds : orEmpty(daemonSets)) {
            ObjectMeta md = ds.getMetadata();
            List<Container> containers = containers(ds.getSpec() == null ? null : ds.getSpec().getTemplate());
            if (isNfd(containers, md)) {
                // 合并两类工作负载的发现结果，平台内置 NFD 与外部 NFD 可同时存在。
                nfd = recordNfd(result, "DaemonSet", md, release, nfd);
            }
            if (containers.stream().anyMatch(c -> imageIs(c,"k8s-device-plugin") || imageIs(c,"k8s-device-plugin-ubi9"))) {
                result.setAllocationConflict(true);
            }
            if (!isDraDriver(containers)) {
                continue;
            }
            if (md.getUid() != null) {
                knownPluginControllers.add(key(md) + "/" + md.getUid());
            }
            if (!managedDra(md, release) && !managedWslDra(md, release)) {
                result.getStandalonePlugins().add("DaemonSet " + key(md));
            }
        }
        for (Pod pod : orEmpty(pods)) {
            ObjectMeta md = pod.getMetadata();
            if (pod.getSpec() == null || !isDraDriver(pod.getSpec().getContainers())) {
                continue;
            }
            if (pod.getStatus() != null && ("Failed".equals(pod.getStatus().getPhase())
                    || "Succeeded".equals(pod.getStatus().getPhase()))) {
                continue;
            }
            if (md.getOwnerReferences().stream().noneMatch(ref -> "ReplicaSet".equals(ref.getKind()) && Boolean.TRUE.equals(ref.getController()))
                    && md.getOwnerReferences().stream().noneMatch(ref -> "DaemonSet".equals(ref.getKind())
                    && Boolean.TRUE.equals(ref.getController()) && knownPluginControllers.contains(
                            md.getNamespace() + "/" + ref.getName() + "/" + ref.getUid()))) {
                result.getStandalonePlugins().add("Pod " + key(md));
            }
        }
        result.setNfdOwnership(nfd);
        if ("UNKNOWN".equals(nfd) && !result.getBundledNfdPresent()) {
            result.setBundledNfdPresent(null);
        }
        result.setPluginState(!result.getStandalonePlugins().isEmpty() ? "EXTERNAL"
                : deployments == null || daemonSets == null || pods == null ? "UNKNOWN" : "ABSENT");
    }

    /** 记录本次发现的 NFD 和平台内置标记，返回与此前工作负载合并后的归属。 */
    private static String recordNfd(GpuOperatorPreflightDTO result, String kind, ObjectMeta md,
                                    String release, String previous) {
        result.getNfdWorkloads().add(kind + " " + key(md));
        String owner = workloadOwnership(md, release);
        if ("PLATFORM".equals(owner)) {
            result.setBundledNfdPresent(true);
        }
        return ownership(previous, owner);
    }

    private static Controller controller(Deployment dep, String image, String owner) {
        ObjectMeta md = dep.getMetadata();
        DeploymentStatus status = dep.getStatus();
        Integer desired = dep.getSpec() == null ? null : dep.getSpec().getReplicas();
        Integer ready = status == null ? null : status.getReadyReplicas();
        boolean available = desired != null && desired > 0 && ready != null && ready >= desired
                && (status.getReplicas() == null || desired.equals(status.getReplicas()))
                && status.getAvailableReplicas() != null && status.getAvailableReplicas() >= desired
                && status.getUpdatedReplicas() != null && status.getUpdatedReplicas() >= desired
                && md.getGeneration() != null && status.getObservedGeneration() != null
                && status.getObservedGeneration() >= md.getGeneration() && md.getDeletionTimestamp() == null;
        String version = null;
        if (image != null) {
            String repository = image.split("@", 2)[0];
            int tag = repository.lastIndexOf(':');
            if (tag > repository.lastIndexOf('/')) {
                version = repository.substring(tag + 1);
            }
        }
        return new Controller(md.getNamespace(), md.getName(), image, version, available, ready, desired, owner);
    }

    static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    static List<Container> containers(PodTemplateSpec template) {
        PodSpec spec = template == null ? null : template.getSpec();
        return spec == null ? List.of() : spec.getContainers();
    }

    static String key(ObjectMeta md) {
        return md.getNamespace() + "/" + md.getName();
    }

    private static boolean imageIs(Container c, String name) {
        if (c.getImage() == null) {
            return false;
        }
        String ref = c.getImage().split("@", 2)[0];
        return ref.substring(ref.lastIndexOf('/') + 1).split(":", 2)[0].equals(name);
    }

    private static boolean isNfd(List<Container> containers, ObjectMeta md) {
        return "node-feature-discovery".equals(md.getLabels().get("app.kubernetes.io/name"))
                || containers.stream().anyMatch(c -> imageIs(c, "node-feature-discovery")
                || imageIs(c, "node-feature-discovery-minimal"));
    }

    // Only the additional WSL DaemonSet belongs directly to the platform Helm release.
    private static boolean managedWslDra(ObjectMeta md, String release) {
        return "platform-wsl-dra-kubelet-plugin".equals(md.getName())
                && "wsl-dra".equals(md.getLabels().get("app.kubernetes.io/component"))
                && "PLATFORM".equals(workloadOwnership(md, release));
    }

    private static boolean managedDra(ObjectMeta md, String release) {
        return "PLATFORM".equals(release) && NS.equals(md.getNamespace())
                && md.getOwnerReferences().stream().anyMatch(ref -> "GPUCluster".equals(ref.getKind())
                    && ref.getApiVersion()!=null && ref.getApiVersion().startsWith("nvidia.com/")
                    && Boolean.TRUE.equals(ref.getController()));
    }

    static boolean isDraDriver(List<Container> containers) {
        return containers.stream().anyMatch(c -> imageIs(c,"dra-driver-nvidia-gpu"));
    }

}

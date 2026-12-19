package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.Controller;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.NodeEvidence;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.dto.NodePodStatDTO;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReviewBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Observes workload identity, Helm release labels, admission prerequisites and node evidence. */
public class GpuOperatorPreflight {
    private static final String NS = "gpu-operator";
    private static final String RELEASE = "platform-gpu-operator";
    private final KubernetesClient client;
    private final CoreV1NodeOperations nodes;

    public GpuOperatorPreflight(KubernetesClient client, CoreV1NodeOperations nodes) {
        this.client = client;
        this.nodes = nodes;
    }

    public GpuOperatorPreflightDTO inspect(String clusterId) {
        return inspect(clusterId, null);
    }

    /** Reuse a node observation and one all-namespace Pod list for the background validation worker. */
    public GpuOperatorPreflightDTO inspect(String clusterId, List<NodeDTO> validationNodes) {
        var result = new GpuOperatorPreflightDTO();
        {
            var serverVersion = read(result, "get /version", client::getKubernetesVersion);
            if (serverVersion != null) result.setKubernetesVersion(serverVersion.getGitVersion());
        }
        var deployments = read(result, "list deployments.apps（所有命名空间）",
                () -> client.apps().deployments().inAnyNamespace().list().getItems());
        var daemonSets = read(result, "list daemonsets.apps（所有命名空间）",
                () -> client.apps().daemonSets().inAnyNamespace().list().getItems());
        var pods = read(result, "list pods（所有命名空间）", () -> client.pods().inAnyNamespace().list().getItems());
        var revisions = read(result, "list secrets（gpu-operator，Helm release）",
                () -> client.secrets().inNamespace(NS).withLabels(Map.of("owner", "helm", "name", RELEASE)).list().getItems());
        result.setReleaseOwnership(releaseOwnership(clusterId, revisions));
        collectWorkloads(result, deployments, daemonSets, pods);
        var listed = validationNodes != null ? validationNodes : read(result, "list nodes（集群）", () -> nodes.list(null, null));
        if (listed != null) collectNodes(result, listed, pods, daemonSets);
        if (validationNodes != null) {
            if (pods != null) {
                var requests = new HashMap<String, Map<String,Long>>();
                for (var stat : nodes.aggregate(pods)) requests.put(stat.getNodeName(), stat.getDeviceRequests());
                for (var node : validationNodes) {
                    if (node.getGpu() != null) node.getGpu().accountRequests(requests.getOrDefault(node.getName(), Map.of()));
                }
            }
            return result;
        }
        result.setNamespacePolicy(read(result, "get namespaces/gpu-operator", () -> {
            var namespace = client.namespaces().withName(NS).get();
            if (namespace == null) return "ABSENT";
            var label = namespace.getMetadata().getLabels().get("pod-security.kubernetes.io/enforce");
            return label == null ? "UNLABELED" : label.toUpperCase(Locale.ROOT);
        }));
        if (result.getNamespacePolicy() == null) result.setNamespacePolicy("UNKNOWN");
        var policy = read(result, "list clusterpolicies.nvidia.com", () -> {
            try {
                var context = new io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext.Builder()
                        .withGroup("nvidia.com").withVersion("v1").withPlural("clusterpolicies")
                        .withKind("ClusterPolicy").withScope("Cluster").build();
                return !client.genericKubernetesResources(context).list().getItems().isEmpty();
            } catch (KubernetesClientException e) {
                if (e.getCode()==404) return false;
                throw e;
            }
        });
        result.setAllocationConflict(Boolean.TRUE.equals(policy) || result.isAllocationConflict());
        var api = read(result,"resource.k8s.io/v1",() -> client.getApiResources("resource.k8s.io/v1"));
        var version = java.util.regex.Pattern.compile("^v?1[.](\\d+)").matcher(java.util.Objects.toString(result.getKubernetesVersion(),""));
        result.setDraAvailable(version.find() && Integer.parseInt(version.group(1))>=36 && api!=null
                && api.getResources().stream().map(r -> r.getName()).collect(java.util.stream.Collectors.toSet())
                .containsAll(List.of("deviceclasses","resourceslices","resourceclaims")));
        checkPermissions(result);
        GpuInstallationChecks.inspect(client, result);
        return result;
    }

    private static <T> T read(GpuOperatorPreflightDTO result, String scope, Supplier<T> query) {
        try {
            return query.get();
        } catch (KubernetesClientException e) {
            result.getUnknownScopes().add(scope + "（Kubernetes " + e.getCode() + "）");
            return null;
        }
    }

    private static String releaseOwnership(String cluster, List<Secret> revisions) {
        if (revisions == null) return "UNKNOWN";
        if (revisions.isEmpty()) return "ABSENT";
        int latest = 0;
        Map<String, String> latestLabels = Map.of();
        for (var secret : revisions) {
            var md = secret.getMetadata();
            var labels = md.getLabels();
            String revision = labels.get("version");
            if (!"helm.sh/release.v1".equals(secret.getType()) || revision == null
                    || !revision.matches("[1-9][0-9]{0,8}") || !NS.equals(md.getNamespace())
                    || !("sh.helm.release.v1." + RELEASE + ".v" + revision).equals(md.getName())) return "EXTERNAL";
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
        var annotations = md.getAnnotations();
        if (!NS.equals(md.getNamespace()) || !"Helm".equals(md.getLabels().get("app.kubernetes.io/managed-by"))
                || !RELEASE.equals(annotations.get("meta.helm.sh/release-name"))
                || !NS.equals(annotations.get("meta.helm.sh/release-namespace"))) return "EXTERNAL";
        return "ABSENT".equals(release) ? "EXTERNAL" : release;
    }

    /** An observed external object always wins; incomplete reads can never establish absence or ownership. */
    private static String ownership(String a, String b) {
        if ("EXTERNAL".equals(a) || "EXTERNAL".equals(b)) return "EXTERNAL";
        if ("UNKNOWN".equals(a) || "UNKNOWN".equals(b)) return "UNKNOWN";
        if ("PLATFORM".equals(a) || "PLATFORM".equals(b)) return "PLATFORM";
        return "ABSENT";
    }

    private static void collectWorkloads(GpuOperatorPreflightDTO result, List<Deployment> deployments,
                                         List<DaemonSet> daemonSets, List<Pod> pods) {
        String release = result.getReleaseOwnership();
        String operator = deployments == null ? ownership("UNKNOWN", release) : release;
        String nfd = deployments == null || daemonSets == null ? "UNKNOWN" : "ABSENT";
        for (var deployment : orEmpty(deployments)) {
            var md = deployment.getMetadata();
            var template = deployment.getSpec() == null ? null : deployment.getSpec().getTemplate();
            List<Container> containers = containers(template);
            var controller = containers.stream().filter(c -> imageIs(c, "gpu-operator")).findFirst();
            if (controller.isPresent() || (NS.equals(md.getNamespace()) && NS.equals(md.getName()))
                    || NS.equals(md.getLabels().get("app.kubernetes.io/name")) && NS.equals(md.getName())) {
                String owner = workloadOwnership(md, release);
                // A same-name controller without the chart's operator image is a collision.
                if (controller.isEmpty()) owner = "EXTERNAL";
                result.getControllers().add(controller(deployment, controller.map(Container::getImage).orElse(null), owner));
                operator = ownership(operator, owner);
            }
            if (isNfd(containers, md)) {
                result.getNfdWorkloads().add("Deployment " + key(md));
                String owner = workloadOwnership(md, release);
                if ("PLATFORM".equals(owner)) result.setBundledNfdPresent(true);
                nfd = ownership(nfd, owner);
            }
            if (isDraDriver(containers) && !managedDra(md,release)) result.getStandalonePlugins().add("Deployment " + key(md));
        }
        result.setOperatorOwnership(operator);
        Set<String> knownPluginControllers = new HashSet<>();
        for (var ds : orEmpty(daemonSets)) {
            var md = ds.getMetadata();
            var containers = containers(ds.getSpec() == null ? null : ds.getSpec().getTemplate());
            if (isNfd(containers, md)) {
                result.getNfdWorkloads().add("DaemonSet " + key(md));
                String owner = workloadOwnership(md, release);
                if ("PLATFORM".equals(owner)) result.setBundledNfdPresent(true);
                nfd = ownership(nfd, owner);
            }
            if (containers.stream().anyMatch(c -> imageIs(c,"k8s-device-plugin") || imageIs(c,"k8s-device-plugin-ubi9")))
                result.setAllocationConflict(true);
            if (isDraDriver(containers)) {
                if (md.getUid() != null) knownPluginControllers.add(key(md) + "/" + md.getUid());
                if (!managedDra(md, release) && !managedWslDra(md, release))
                    result.getStandalonePlugins().add("DaemonSet " + key(md));
            }
        }
        for (var pod : orEmpty(pods)) {
            var md = pod.getMetadata();
            if (pod.getSpec() == null || !isDraDriver(pod.getSpec().getContainers())) continue;
            if (pod.getStatus() != null && ("Failed".equals(pod.getStatus().getPhase())
                    || "Succeeded".equals(pod.getStatus().getPhase()))) continue;
            if (md.getOwnerReferences().stream().noneMatch(ref -> "ReplicaSet".equals(ref.getKind()) && Boolean.TRUE.equals(ref.getController()))
                    && md.getOwnerReferences().stream().noneMatch(ref -> "DaemonSet".equals(ref.getKind())
                    && Boolean.TRUE.equals(ref.getController()) && knownPluginControllers.contains(
                            md.getNamespace() + "/" + ref.getName() + "/" + ref.getUid()))) {
                result.getStandalonePlugins().add("Pod " + key(md));
            }
        }
        result.setNfdOwnership(nfd);
        if ("UNKNOWN".equals(nfd) && !result.getBundledNfdPresent()) result.setBundledNfdPresent(null);
        result.setPluginState(!result.getStandalonePlugins().isEmpty() ? "EXTERNAL"
                : deployments == null || daemonSets == null || pods == null ? "UNKNOWN" : "ABSENT");
    }

    private static Controller controller(Deployment dep, String image, String owner) {
        var md = dep.getMetadata();
        var status = dep.getStatus();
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
            if (tag > repository.lastIndexOf('/')) version = repository.substring(tag + 1);
        }
        return new Controller(md.getNamespace(), md.getName(), image, version, available, ready, desired, owner);
    }

    private static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    private static List<Container> containers(PodTemplateSpec template) {
        PodSpec spec = template == null ? null : template.getSpec();
        return spec == null ? List.of() : spec.getContainers();
    }

    private static String key(ObjectMeta md) {
        return md.getNamespace() + "/" + md.getName();
    }

    private static boolean imageIs(Container c, String name) {
        if (c.getImage() == null) return false;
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

    private static boolean isDraDriver(List<Container> containers) {
        return containers.stream().anyMatch(c -> imageIs(c,"dra-driver-nvidia-gpu"));
    }

    private static void collectNodes(GpuOperatorPreflightDTO result, List<NodeDTO> nodes, List<Pod> pods,
                                     List<DaemonSet> daemonSets) {
        Map<String, NodePodStatDTO> stats = new HashMap<>();
        for (var node : nodes) {
            var stat = new NodePodStatDTO();
            stat.setNodeName(node.getName());
            stats.put(node.getName(), stat);
        }
        GpuPodInventory.observeOperands(orEmpty(pods), orEmpty(daemonSets), new ArrayList<>(stats.values()));
        var plugins = runningPlugins(orEmpty(pods), orEmpty(daemonSets));
        int discovered = 0;
        int reported = 0;
        for (var node : nodes) {
            var gpu = node.getGpu();
            String discovery = gpu == null ? "ABSENT" : gpu.getDiscovery();
            if ("DISCOVERED".equals(discovery) || "REPORTED".equals(discovery)) discovered++;
            if (gpu != null && gpu.getResources().values().stream().anyMatch(resource ->
                    positive(resource.getCapacity()) || positive(resource.getAllocatable()))) reported++;
            var operands = stats.get(node.getName()).getGpuOperands();
            if (gpu != null && operands != null) {
                observe(gpu.getDriver(), operands.get("driver"));
            }
            var plugin = plugins.get(node.getName());
            result.getNodes().add(new NodeEvidence(node.getName(), node.getOs(), node.getOsImage(), node.getKernelVersion(),
                    node.getContainerRuntimeVersion(), discovery, gpu == null ? null : gpu.getProduct(),
                    gpu == null ? List.of() : List.copyOf(gpu.getResources().keySet()), gpu == null ? null : gpu.getDriver(),
                    gpu == null ? null : gpu.getToolkit(), node.getLabels() != null
                    && "false".equals(node.getLabels().get("nvidia.com/gpu.deploy.driver")),
                    plugin == null ? null : plugin.version(), plugin == null ? null : plugin.imageId(),
                    NfdGpuDiscovery.wslGpuHint(node)));
        }
        result.setDiscoveredGpuNodes(discovered);
        result.setReportedGpuNodes(reported);
    }

    private record Plugin(String version, String imageId) {}

    private static final java.util.regex.Pattern PLUGIN_TAG = java.util.regex.Pattern.compile(
            "(?:^|/)dra-driver-nvidia-gpu:(v?[0-9][^@/]*)(?:@.*)?$");

    private static Map<String, Plugin> runningPlugins(List<Pod> pods, List<DaemonSet> sets) {
        Set<String> known = new HashSet<>();
        for (var set : sets) {
            var md = set.getMetadata();
            if (md.getUid() != null && set.getSpec() != null
                    && isDraDriver(containers(set.getSpec().getTemplate()))) known.add(key(md) + "/" + md.getUid());
        }
        Map<String, Plugin> result = new HashMap<>();
        for (var pod : pods) {
            var md = pod.getMetadata();
            if (pod.getSpec() == null || pod.getSpec().getNodeName() == null || pod.getStatus() == null
                    || md.getDeletionTimestamp() != null || !"Running".equals(pod.getStatus().getPhase())) continue;
            boolean owned = md.getOwnerReferences().stream().anyMatch(ref -> Boolean.TRUE.equals(ref.getController())
                    && "DaemonSet".equals(ref.getKind()) && known.contains(md.getNamespace() + "/" + ref.getName() + "/" + ref.getUid()));
            if (!owned) continue;
            for (var status : pod.getStatus().getContainerStatuses()) {
                if (!Boolean.TRUE.equals(status.getReady()) || status.getImage() == null) continue;
                var tag = PLUGIN_TAG.matcher(status.getImage());
                if (!tag.find()) {
                    // containerd can report only repo@digest for a tag@digest reference.
                    int at = status.getImage().lastIndexOf("@sha256:");
                    if (at < 0) continue;
                    String digest = status.getImage().substring(at);
                    var pinned = pod.getSpec().getContainers().stream()
                            .filter(c -> status.getName() != null && status.getName().equals(c.getName()))
                            .map(Container::getImage).filter(image -> image != null && image.endsWith(digest))
                            .findFirst().orElse("");
                    tag = PLUGIN_TAG.matcher(pinned);
                    if (!tag.find()) continue;
                }
                var observed = new Plugin(tag.group(1), status.getImageID());
                result.merge(pod.getSpec().getNodeName(), observed, (a, b) -> a.equals(b) ? a : new Plugin(null, null));
            }
        }
        return result;
    }

    private static boolean positive(Long count) {
        return count != null && count > 0;
    }

    private static void observe(NodeGpuDTO.Owner owner, String evidence) {
        if (evidence == null) return;
        if ("EXTERNAL".equals(owner.getObserved())) {
            owner.setObserved("CONFLICT");
            owner.setEvidence(owner.getEvidence() + "；同时观测到 " + evidence);
        } else {
            owner.setObserved("OPERATOR");
            owner.setEvidence(evidence);
        }
    }

    private record Permission(String group, String resource, boolean namespaced) {}

    private void checkPermissions(GpuOperatorPreflightDTO result) {
        // Authorization reviews are evaluated by the API server and never persisted.
        var required = new ArrayList<>(List.of(new Permission("", "secrets", true),
                new Permission("resource.k8s.io","deviceclasses",false), new Permission("apps", "deployments", true), new Permission("apiextensions.k8s.io", "customresourcedefinitions", false),
                new Permission("rbac.authorization.k8s.io", "clusterroles", false),
                new Permission("rbac.authorization.k8s.io", "clusterrolebindings", false)));
        if ("ABSENT".equals(result.getNamespacePolicy())) required.add(new Permission("", "namespaces", false));
        boolean complete = true;
        for (var permission : required) {
            for (var verb : List.of("create", "patch")) {
                if ("namespaces".equals(permission.resource()) && "patch".equals(verb)) continue;
                var review = new SelfSubjectAccessReviewBuilder().withNewSpec().withNewResourceAttributes()
                        .withGroup(permission.group()).withResource(permission.resource()).withVerb(verb)
                        .withNamespace(permission.namespaced() ? NS : null).endResourceAttributes().endSpec().build();
                var answer = read(result, "selfsubjectaccessreviews.authorization.k8s.io（安装权限）",
                        () -> client.authorization().v1().selfSubjectAccessReview().create(review));
                if (answer == null || answer.getStatus() == null || answer.getStatus().getAllowed() == null) {
                    result.setPrerequisitesAccess(result.getMissingPermissions().isEmpty() ? "UNKNOWN" : "DENIED");
                    return;
                }
                var status = answer.getStatus();
                String scope = verb + " " + permission.resource() + (permission.group().isEmpty() ? "" : "." + permission.group())
                        + (permission.namespaced() ? "（gpu-operator）" : "（集群）");
                if (Boolean.TRUE.equals(status.getAllowed())) continue;
                if (status.getEvaluationError() != null && !status.getEvaluationError().isBlank()) {
                    result.getUnknownScopes().add("权限判定 " + scope);
                    complete = false;
                } else {
                    result.getMissingPermissions().add(scope);
                }
            }
        }
        result.setPrerequisitesAccess(!result.getMissingPermissions().isEmpty() ? "DENIED" : complete ? "ALLOWED" : "UNKNOWN");
    }
}

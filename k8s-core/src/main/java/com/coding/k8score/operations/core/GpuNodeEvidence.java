package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.NodeEvidence;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.dto.NodePodStatDTO;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.coding.k8score.operations.core.GpuRuntimeInventory.*;

/** Join node observations to the running driver and DRA plugin by owner UID. */
final class GpuNodeEvidence {
    private GpuNodeEvidence() {}
    /** 汇总节点上的 GPU 观测证据。 */
    static void collectNodes(GpuOperatorPreflightDTO result, List<NodeDTO> nodes, List<Pod> pods,
                                     List<DaemonSet> daemonSets) {
        Map<String, NodePodStatDTO> stats = new HashMap<>();
        for (NodeDTO node : nodes) {
            NodePodStatDTO stat = new NodePodStatDTO();
            stat.setNodeName(node.getName());
            stats.put(node.getName(), stat);
        }
        GpuPodInventory.observeOperands(orEmpty(pods), orEmpty(daemonSets), new ArrayList<>(stats.values()));
        Map<String, Plugin> plugins = runningPlugins(orEmpty(pods), orEmpty(daemonSets));
        int discovered = 0;
        int reported = 0;
        int available = 0;
        for (NodeDTO node : nodes) {
            NodeGpuDTO gpu = node.getGpu();
            String discovery = gpu == null ? "ABSENT" : gpu.getDiscovery();
            if ("DISCOVERED".equals(discovery) || "REPORTED".equals(discovery)) {
                discovered++;
            }
            if (gpu != null && gpu.getResources().values().stream().anyMatch(resource ->
                    positive(resource.getCapacity()) || positive(resource.getAllocatable()))) {
                reported++;
            }
            String availability = availability(node);
            if ("AVAILABLE".equals(availability)) {
                available++;
            }
            Map<String, String> operands = stats.get(node.getName()).getGpuOperands();
            if (gpu != null && operands != null) {
                observe(gpu.getDriver(), operands.get("driver"));
            }
            Plugin plugin = plugins.get(node.getName());
            result.getNodes().add(new NodeEvidence(node.getName(), node.getOs(), node.getOsImage(), node.getKernelVersion(),
                    node.getContainerRuntimeVersion(), discovery, gpu == null ? null : gpu.getProduct(),
                    gpu == null ? List.of() : List.copyOf(gpu.getResources().keySet()), gpu == null ? null : gpu.getDriver(),
                    gpu == null ? null : gpu.getToolkit(), node.getLabels() != null
                    && "false".equals(node.getLabels().get("nvidia.com/gpu.deploy.driver")),
                    plugin == null ? null : plugin.version(), plugin == null ? null : plugin.imageId(),
                    NfdGpuDiscovery.wslGpuHint(node), availability));
        }
        result.setDiscoveredGpuNodes(discovered);
        result.setReportedGpuNodes(reported);
        result.setAvailableGpuNodes(available);
    }

    static String availability(NodeDTO node) {
        // 结合节点污点和状态判断离线情况，不能只看设备数量。
        if ((node.getTaints() != null && node.getTaints().stream().anyMatch(t ->
                "node.kubernetes.io/unreachable".equals(t.getKey())))
                || ("Unknown".equals(node.getStatus()) && node.getConditions() != null && node.getConditions().stream()
                .anyMatch(c -> "Ready".equals(c.getType()) && "NodeStatusUnknown".equals(c.getReason())))) {
            return "OFFLINE";
        }
        if (!"True".equals(node.getStatus())) {
            return "False".equals(node.getStatus()) ? "NOT_READY" : "UNKNOWN";
        }
        if (Boolean.TRUE.equals(node.getUnschedulable())) {
            return "CORDONED";
        }
        if (node.getGpu() == null || node.getGpu().getResources().isEmpty()) {
            return "NO_REPORT";
        }
        return node.getGpu().getResources().values().stream().anyMatch(r -> positive(r.getAllocatable()))
                ? "AVAILABLE" : "NO_CAPACITY";
    }

    /**
     * 用于识别设备插件的版本和镜像标识。
     *
     * @param version 设备插件版本
     * @param imageId 插件容器的镜像标识
     */
    private record Plugin(String version, String imageId) {}

    private static final Pattern PLUGIN_TAG = Pattern.compile(
            "(?:^|/)dra-driver-nvidia-gpu:(v?[0-9][^@/]*)(?:@.*)?$");

    /** 查找正在运行的设备插件。 */
    private static Map<String, Plugin> runningPlugins(List<Pod> pods, List<DaemonSet> sets) {
        Set<String> known = new HashSet<>();
        for (DaemonSet set : sets) {
            ObjectMeta md = set.getMetadata();
            if (md.getUid() != null && set.getSpec() != null
                    && isDraDriver(containers(set.getSpec().getTemplate()))) {
                known.add(key(md) + "/" + md.getUid());
            }
        }
        Map<String, Plugin> result = new HashMap<>();
        for (Pod pod : pods) {
            ObjectMeta md = pod.getMetadata();
            if (pod.getSpec() == null || pod.getSpec().getNodeName() == null || pod.getStatus() == null
                    || md.getDeletionTimestamp() != null || !"Running".equals(pod.getStatus().getPhase())) {
                continue;
            }
            boolean owned = md.getOwnerReferences().stream().anyMatch(ref -> Boolean.TRUE.equals(ref.getController())
                    && "DaemonSet".equals(ref.getKind()) && known.contains(md.getNamespace() + "/" + ref.getName() + "/" + ref.getUid()));
            if (!owned) {
                continue;
            }
            for (ContainerStatus status : pod.getStatus().getContainerStatuses()) {
                // 仅采信已就绪的驱动容器，版本或镜像标识冲突时将节点标记为未知。
                recordPlugin(pod, status, result);
            }
        }
        return result;
    }

    /** 运行时只返回镜像摘要时，必须匹配同名容器及同一摘要才能从声明中读取版本。 */
    private static void recordPlugin(Pod pod, ContainerStatus status, Map<String, Plugin> result) {
        if (!Boolean.TRUE.equals(status.getReady()) || status.getImage() == null) {
            return;
        }
        Matcher tag = PLUGIN_TAG.matcher(status.getImage());
        if (!tag.find()) {
            // 以运行中的摘要核对 Pod 声明，避免套用升级后的其他版本。
            int at = status.getImage().lastIndexOf("@sha256:");
            if (at < 0) {
                return;
            }
            String digest = status.getImage().substring(at);
            String pinned = pod.getSpec().getContainers().stream()
                    .filter(c -> status.getName() != null && status.getName().equals(c.getName()))
                    .map(Container::getImage).filter(image -> image != null && image.endsWith(digest))
                    .findFirst().orElse("");
            tag = PLUGIN_TAG.matcher(pinned);
            if (!tag.find()) {
                return;
            }
        }
        Plugin observed = new Plugin(tag.group(1), status.getImageID());
        result.merge(pod.getSpec().getNodeName(), observed, (a, b) -> a.equals(b) ? a : new Plugin(null, null));
    }

    private static boolean positive(Long count) {
        return count != null && count > 0;
    }

    private static void observe(NodeGpuDTO.Owner owner, String evidence) {
        if (evidence == null) {
            return;
        }
        if ("EXTERNAL".equals(owner.getObserved())) {
            owner.setObserved("CONFLICT");
            owner.setEvidence(owner.getEvidence() + "；同时观测到 " + evidence);
        } else {
            owner.setObserved("OPERATOR");
            owner.setEvidence(evidence);
        }
    }

}

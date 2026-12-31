package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodePodStatDTO;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.List;
import java.util.Map;

/** 从 Pod 的资源请求和绑定信息汇总 GPU 使用情况。 */
@Slf4j
final class GpuPodInventory {
    private GpuPodInventory() {}

    static Map<String, Long> requests(Pod pod) {
        Map<String, Long> sidecars = new HashMap<>();
        Map<String, Long> peak = new HashMap<>();
        for (Container init : pod.getSpec().getInitContainers()) {
            HashMap<String, Long> stage = new HashMap<>(sidecars);
            add(stage, init);
            if ("Always".equals(init.getRestartPolicy())) {
                sidecars = stage;
            }
            stage.forEach((key, value) -> peak.merge(key, value, Long::max));
        }
        for (Container app : pod.getSpec().getContainers()) {
            add(sidecars, app);
        }
        sidecars.forEach((key, value) -> peak.merge(key, value, Long::max));
        pod.getSpec().getOverhead().forEach((key, value) -> {
            if (key.contains("/")) {
                peak.merge(key, value.getNumericalAmount().longValueExact(), Long::sum);
            }
        });
        return peak;
    }

    private static void add(Map<String, Long> sum, Container c) {
        if (c.getResources() == null) {
            return;
        }
        HashMap<String, Quantity> values = new HashMap<String, Quantity>(c.getResources().getLimits());
        values.putAll(c.getResources().getRequests());
        values.forEach((key, value) -> {
            if (key.contains("/")) {
                sum.merge(key, value.getNumericalAmount().longValueExact(), Long::sum);
            }
        });
    }

    static void bindings(Pod pod, Map<String, Set<String>> byKey) {
        if (pod.getMetadata() == null || pod.getMetadata().getNamespace() == null || pod.getMetadata().getName() == null) {
            return;
        }
        String prefix = pod.getMetadata().getNamespace() + "/" + pod.getMetadata().getName() + "/";
        ArrayList<Container> containers = new ArrayList<>(pod.getSpec().getContainers());
        containers.addAll(pod.getSpec().getInitContainers());
        for (Container container : containers) {
            HashMap<String, Long> requests = new HashMap<String, Long>();
            add(requests, container);
            requests.forEach((key, count) -> {
                if (count > 0) {
                    byKey.computeIfAbsent(key, unused -> new TreeSet<>()).add(prefix + container.getName());
                }
            });
        }
    }

    private static String component(Pod p) {
        if (p.getMetadata() == null || p.getSpec() == null || p.getSpec().getNodeName() == null
                || p.getStatus() == null || !"Running".equals(p.getStatus().getPhase())
                || p.getMetadata().getDeletionTimestamp() != null) {
            return null;
        }
        for (ContainerStatus c : p.getStatus().getContainerStatuses()) {
            if (!Boolean.TRUE.equals(c.getReady())) {
                continue;
            }
            if ("nvidia-driver-ctr".equals(c.getName())) {
                return "driver";
            }
        }
        return null;
    }

    static void observeOperands(KubernetesClient client, List<Pod> pods, List<NodePodStatDTO> stats) {
        List<Pod> candidates = pods.stream().filter(p -> component(p) != null).toList();
        if (candidates.isEmpty()) {
            return;
        }
        try {
            observeOperands(candidates, client.apps().daemonSets().inAnyNamespace().list().getItems(), stats);
        } catch (KubernetesClientException failure) {
            // 缺少可选权限或对象时仍返回已有盘点结果，其他故障只记录状态码。
            if (failure.getCode() != 403 && failure.getCode() != 404) {
                log.warn("读取 GPU 驱动 DaemonSet 失败，状态码 {}", failure.getCode());
            }
        }
    }

    static void observeOperands(List<Pod> pods, List<DaemonSet> daemonSets, List<NodePodStatDTO> stats) {
        Map<String, String> controllers = new HashMap<>();
        for (DaemonSet ds : daemonSets) {
            ObjectMeta m = ds.getMetadata();
            if (m.getUid() != null && m.getOwnerReferences().stream().anyMatch(o -> o.getApiVersion() != null
                    && o.getApiVersion().startsWith("nvidia.com/") && "NVIDIADriver".equals(o.getKind()))) {
                controllers.put(m.getUid(), m.getNamespace() + "/" + m.getName());
            }
        }
        Map<String, NodePodStatDTO> byNode = new HashMap<>();
        stats.forEach(stat -> byNode.put(stat.getNodeName(), stat));
        for (Pod pod : pods) {
            String operand = component(pod);
            if (operand == null) {
                continue;
            }
            NodePodStatDTO stat = byNode.get(pod.getSpec().getNodeName());
            // 仅接纳与已发现的驱动 DaemonSet 身份一致的控制器引用。
            recordOperands(pod, stat, controllers, operand);
        }
    }

    /** 核对属主 UID、命名空间和名称后才登记节点上的驱动组件。 */
    private static void recordOperands(Pod pod, NodePodStatDTO stat, Map<String, String> controllers, String operand) {
        for (OwnerReference owner : pod.getMetadata().getOwnerReferences()) {
            String ds = controllers.get(owner.getUid());
            if (stat == null || ds == null || !Boolean.TRUE.equals(owner.getController())
                    || !"DaemonSet".equals(owner.getKind())
                    || !ds.equals(pod.getMetadata().getNamespace() + "/" + owner.getName())) {
                continue;
            }
            if (stat.getGpuOperands() == null) {
                stat.setGpuOperands(new HashMap<>());
            }
            stat.getGpuOperands().put(operand, ds + " → " + pod.getMetadata().getName());
        }
    }
}

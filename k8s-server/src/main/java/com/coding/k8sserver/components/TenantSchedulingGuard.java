package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.security.ControlPlaneScheduling;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.common.security.ControlPlaneScheduling.ROLE_KEYS;

/** 在写入前校验租户调度意图。即使控制面没有 NoSchedule 污点，也必须从每个候选分支排除它。 */
@Component
@RequiredArgsConstructor
public class TenantSchedulingGuard {
    private static final KubernetesSerialization K8S = new KubernetesSerialization();
    private static final String REQUIRED = "requiredDuringSchedulingIgnoredDuringExecution";
    private final ResourceAccessResolver access;
    private final KubernetesClientFactory clients;

    public void enforce(String clusterId, PodSpec spec) {
        if (spec == null || access.allowsControlPlaneScheduling(clusterId)) return;
        var fields = schedulingFields(spec);
        validate(clusterId, fields);
        var affinity = constrainedAffinity(fields);
        spec.setAffinity(K8S.convertValue(affinity, io.fabric8.kubernetes.api.model.Affinity.class));
    }

    /** 扩容不能悄悄改动原有模板。旧模板缺少保护时需先保存一次工作负载。 */
    public void validateScale(String clusterId, PodSpec spec) {
        if (spec == null || access.allowsControlPlaneScheduling(clusterId)) return;
        validateExisting(clusterId, schedulingFields(spec));
    }

    /** 已生成的每个服务都要经过这里，包含灰度副本。先合并 GPU 的约束，再追加控制面排除条件。 */
    public java.util.function.Consumer<Map<String, Object>> forApplication(String clusterId) {
        if (access.allowsControlPlaneScheduling(clusterId)) return workload -> {};
        return workload -> {
            validate(clusterId, workload);
            workload.put("affinity", constrainedAffinity(workload));
        };
    }

    /** 重试或恢复发布可能复用策略变更前的清单。不能只相信创建发布单时的校验。 */
    public void validateManifest(String clusterId, String manifest) {
        if (access.allowsControlPlaneScheduling(clusterId)) return;
        for (var item : ManifestApplier.parse(manifest)) {
            var spec = podSpec(item);
            if (spec != null) validateExisting(clusterId, spec);
        }
    }

    private void validateExisting(String clusterId, Map<String, Object> spec) {
        validate(clusterId, spec);
        if (!hasText(spec.get("nodeName")) && !constrainedAffinity(spec).equals(spec.get("affinity"))) {
            throw denied("原有模板缺少控制面排除条件，请先重新保存工作负载或重新生成发布清单");
        }
    }

    private void validate(String clusterId, Map<String, Object> spec) {
        ControlPlaneScheduling.validate(spec);
        // nodeName 绕过调度器，硬亲和性和 NoSchedule 都不能拦住它。
        if (hasText(spec.get("nodeName"))) {
            String name = (String) spec.get("nodeName");
            var node = clients.getAdminClient(clusterId).nodes().withName(name).get();
            if (node == null || node.getMetadata() == null || node.getMetadata().getDeletionTimestamp() != null) {
                throw denied("无法确认指定节点 " + name + " 的角色，请重新选择工作节点");
            }
            if (controlPlane(node)) throw denied("禁止将租户工作负载固定到控制面节点 " + name);
        }
        Object hostname = map(spec.get("nodeSelector")).get("kubernetes.io/hostname");
        if (hasText(hostname)) {
            var nodes = clients.getAdminClient(clusterId).nodes().withLabel("kubernetes.io/hostname", (String) hostname)
                    .list().getItems();
            if (!nodes.isEmpty() && nodes.stream().allMatch(TenantSchedulingGuard::controlPlane)) {
                throw denied("节点选择器指定了控制面主机 " + hostname + "，请选择工作节点");
            }
        }
    }

    private static boolean controlPlane(Node node) {
        var labels = node.getMetadata().getLabels();
        return labels != null && ROLE_KEYS.stream().anyMatch(labels::containsKey)
                || node.getSpec() != null && node.getSpec().getTaints() != null
                && node.getSpec().getTaints().stream().anyMatch(t -> ROLE_KEYS.contains(t.getKey()));
    }

    /** 复制即将修改的分支，保留 GPU 节点池、软亲和和 Pod 亲和性。空 term 原本不匹配任何节点，不能把它放宽。 */
    static Map<String, Object> constrainedAffinity(Map<String, ?> spec) {
        var affinity = map(spec.get("affinity"));
        var node = map(affinity.get("nodeAffinity"));
        var required = map(node.get(REQUIRED));
        boolean create = node.get(REQUIRED) == null;
        List<?> terms = create ? List.of(Map.of()) : list(required.get("nodeSelectorTerms"));
        if (terms.isEmpty()) throw denied("节点亲和性必选条件不能为空");
        var branches = new ArrayList<Map<String, Object>>();
        for (var raw : terms) {
            var term = map(raw);
            var expressions = new ArrayList<Object>(list(term.get("matchExpressions")));
            if (!create && expressions.isEmpty() && list(term.get("matchFields")).isEmpty()) {
                throw denied("节点亲和性必选分支不能为空");
            }
            for (String key : ROLE_KEYS) {
                if (expressions.stream().noneMatch(e -> e instanceof Map<?, ?> match
                        && key.equals(match.get("key")) && "DoesNotExist".equals(match.get("operator")))) {
                    expressions.add(Map.of("key", key, "operator", "DoesNotExist"));
                }
            }
            term.put("matchExpressions", expressions);
            branches.add(term);
        }
        required.put("nodeSelectorTerms", branches);
        node.put(REQUIRED, required);
        affinity.put("nodeAffinity", node);
        return affinity;
    }

    private static Map<String, Object> podSpec(GenericKubernetesResource item) {
        var spec = map(item.getAdditionalProperties().get("spec"));
        return switch (item.getKind()) {
            case "Pod" -> spec;
            case "Deployment", "DaemonSet", "ReplicaSet", "StatefulSet", "Job", "ReplicationController" ->
                    map(map(spec.get("template")).get("spec"));
            case "CronJob" -> map(map(map(map(spec.get("jobTemplate")).get("spec")).get("template")).get("spec"));
            default -> null;
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> schedulingFields(PodSpec spec) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("tolerations", spec.getTolerations());
        fields.put("nodeName", spec.getNodeName());
        fields.put("nodeSelector", spec.getNodeSelector());
        fields.put("affinity", spec.getAffinity());
        return K8S.convertValue(fields, Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> l ? l : List.of();
    }

    private static boolean hasText(Object value) {
        return value instanceof String s && !s.isBlank();
    }

    private static CloudPlatformException denied(String message) {
        return new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, message);
    }
}

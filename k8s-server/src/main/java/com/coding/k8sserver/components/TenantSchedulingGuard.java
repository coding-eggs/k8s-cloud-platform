package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.security.ControlPlaneScheduling;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Toleration;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.function.BooleanSupplier;

import static com.coding.common.security.ControlPlaneScheduling.ROLE_KEYS;

/** 校验租户显式容忍和直接绑节点的权限，不改写 Pod 模板。 */
@Component
@RequiredArgsConstructor
public class TenantSchedulingGuard {
    private final ResourceAccessResolver access;
    private final KubernetesClientFactory clients;
    private final RestrictedResourceAccess restricted;

    /**
     * 对租户工作负载执行调度限制检查。
     *
     * @param clusterId 目标集群标识
     * @param spec 工作负载的 Pod 模板，缺省时跳过
     * @throws CloudPlatformException 目标节点无效或当前操作者无权使用指定的控制面调度条件
     */
    public void enforce(String clusterId, PodSpec spec) {
        if (spec == null || access.isPlatformSide()) {
            return;
        }
        // 只有控制面容忍、通配容忍或直绑控制面时才需要查管理员角色。
        BooleanSupplier canManage = BusinessResourcePolicy.forOperation(restricted);
        if (spec.getTolerations() != null) {
            for (Toleration t : spec.getTolerations()) {
                if (t != null) {
                    ControlPlaneScheduling.validateToleration(t.getKey(), t.getOperator(), canManage);
                }
            }
        }
        // 即使具有管理权限，也要先确认指定节点仍然存在。
        validateBinding(clusterId, spec.getNodeName(), canManage);
    }

    /**
     * 校验应用配置中的调度条件。
     *
     * @param clusterId 目标集群标识
     * @param workload 应用工作负载的调度配置
     * @throws CloudPlatformException 指定节点无效或调度条件超出当前权限
     */
    public void validateApplication(String clusterId, Map<String, Object> workload) {
        if (!access.isPlatformSide()) {
            // 同一次校验中的容忍和直接绑定共用权限结果。
            validate(clusterId, workload, BusinessResourcePolicy.forOperation(restricted));
        }
    }

    /** 重试、恢复和回滚可能使用旧清单。这里只校验当前权限，不能根据规则外形删除用户亲和性。 */
    public void validateManifest(String clusterId, String manifest) {
        if (access.isPlatformSide()) {
            return;
        }
        // 只在这一份清单内复用角色结果，不继承预览或历史发布时的身份。
        BooleanSupplier canManage = BusinessResourcePolicy.forOperation(restricted);
        for (GenericKubernetesResource item : ManifestApplier.parse(manifest)) {
            Map<String, ?> spec = podSpec(item);
            if (spec != null) {
                validate(clusterId, spec, canManage);
            }
        }
    }

    private void validate(String clusterId, Map<String, ?> spec, BooleanSupplier canManage) {
        ControlPlaneScheduling.validate(spec, canManage);
        if (spec.get("nodeName") instanceof String name) {
            validateBinding(clusterId, name, canManage);
        }
    }

    // nodeName 绕过调度器，直绑无污点的控制面也要核对管理员身份。
    private void validateBinding(String clusterId, String name, BooleanSupplier canManage) {
        if (name == null || name.isBlank()) {
            return;
        }
        // 使用管理端客户端读取节点角色，节点不存在或正在删除时拒绝直接绑定。
        Node node = clients.getAdminClient(clusterId).nodes().withName(name).get();
        if (node == null || node.getMetadata() == null || node.getMetadata().getDeletionTimestamp() != null) {
            throw denied("无法确认指定节点 " + name + " 的角色，请重新选择工作节点");
        }
        if (controlPlane(node) && !canManage.getAsBoolean()) {
            throw denied("当前账号不能将工作负载直接绑定到控制面节点 " + name + "，请选择工作节点");
        }
    }

    private static boolean controlPlane(Node node) {
        Map<String, String> labels = node.getMetadata().getLabels();
        return labels != null && ROLE_KEYS.stream().anyMatch(labels::containsKey)
                || node.getSpec() != null && node.getSpec().getTaints() != null
                && node.getSpec().getTaints().stream().anyMatch(t -> ROLE_KEYS.contains(t.getKey()));
    }

    private static Map<String, ?> podSpec(GenericKubernetesResource item) {
        Map<String, ?> spec = map(item.getAdditionalProperties().get("spec"));
        // Pod 直接取自身规格，普通控制器取 Pod 模板，CronJob 还需先进入 Job 模板。
        return switch (item.getKind()) {
            case "Pod" -> spec;
            case "Deployment", "DaemonSet", "ReplicaSet", "StatefulSet", "Job", "ReplicationController" ->
                    map(map(spec.get("template")).get("spec"));
            case "CronJob" -> map(map(map(map(spec.get("jobTemplate")).get("spec")).get("template")).get("spec"));
            default -> null;
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, ?> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, ?>) m : Map.of();
    }

    private static CloudPlatformException denied(String message) {
        return new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, message);
    }
}

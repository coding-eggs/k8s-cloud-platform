package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReview;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReviewBuilder;
import io.fabric8.kubernetes.api.model.authorization.v1.SubjectAccessReviewStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.coding.k8score.operations.core.GpuRuntimeInventory.NS;
import static com.coding.k8score.operations.core.GpuRuntimeInventory.read;

/** Live installation checks. Never invoked by the validation queue or tenant GPU picker. */
public class GpuOperatorPreflight {
    private final KubernetesClient client;
    private final CoreV1NodeOperations nodes;

    public GpuOperatorPreflight(KubernetesClient client, CoreV1NodeOperations nodes) {
        this.client = client;
        this.nodes = nodes;
    }

    /**
     * 在安装前检查 GPU Operator 所需的集群条件。
     *
     * @param clusterId 目标集群标识
     */
    public GpuOperatorPreflightDTO inspect(String clusterId) {
        GpuOperatorPreflightDTO result = new GpuOperatorPreflightDTO();
        List<NodeDTO> listed = read(result, "list nodes（集群）", () -> nodes.list(null, null));
        GpuRuntimeInventory.collect(result, client, clusterId, listed);
        result.setNamespacePolicy(read(result, "get namespaces/gpu-operator", () -> {
            Namespace namespace = client.namespaces().withName(NS).get();
            if (namespace == null) {
                return "ABSENT";
            }
            String label = namespace.getMetadata().getLabels().get("pod-security.kubernetes.io/enforce");
            return label == null ? "UNLABELED" : label.toUpperCase(Locale.ROOT);
        }));
        if (result.getNamespacePolicy() == null) {
            result.setNamespacePolicy("UNKNOWN");
        }
        Boolean policy = read(result, "list clusterpolicies.nvidia.com", () -> {
            try {
                CustomResourceDefinitionContext context = new CustomResourceDefinitionContext.Builder()
                        .withGroup("nvidia.com").withVersion("v1").withPlural("clusterpolicies")
                        .withKind("ClusterPolicy").withScope("Cluster").build();
                return !client.genericKubernetesResources(context).list().getItems().isEmpty();
            } catch (KubernetesClientException e) {
                // 仅把未找到资源映射为否定结果，保留与其他访问失败的区别。
                if (e.getCode()==404) {
                    return false;
                }
                throw e;
            }
        });
        result.setAllocationConflict(Boolean.TRUE.equals(policy) || result.isAllocationConflict());
        APIResourceList api = read(result,"resource.k8s.io/v1",() -> client.getApiResources("resource.k8s.io/v1"));
        Matcher version = Pattern.compile("^v?1[.](\\d+)").matcher(Objects.toString(result.getKubernetesVersion(),""));
        result.setDraAvailable(version.find() && Integer.parseInt(version.group(1))>=36 && api!=null
                && api.getResources().stream().map(r -> r.getName()).collect(Collectors.toSet())
                .containsAll(List.of("deviceclasses","resourceslices","resourceclaims")));
        checkPermissions(result);
        GpuInstallationChecks.inspect(client, result);
        return result;
    }

    /**
     * 预检所需的资源组、资源名及作用域。
     *
     * @param group 资源所属 API 组
     * @param resource 需要检查权限的资源
     * @param namespaced 是否为命名空间级资源
     */
    private record Permission(String group, String resource, boolean namespaced) {}

    /** 在安装前逐项检查所需的资源访问权限。 */
    private void checkPermissions(GpuOperatorPreflightDTO result) {
        // Authorization reviews are evaluated by the API server and never persisted.
        ArrayList<Permission> required = new ArrayList<>(List.of(new Permission("", "secrets", true),
                new Permission("resource.k8s.io","deviceclasses",false), new Permission("apps", "deployments", true), new Permission("apiextensions.k8s.io", "customresourcedefinitions", false),
                new Permission("rbac.authorization.k8s.io", "clusterroles", false),
                new Permission("rbac.authorization.k8s.io", "clusterrolebindings", false)));
        if ("ABSENT".equals(result.getNamespacePolicy())) {
            required.add(new Permission("", "namespaces", false));
        }
        boolean complete = true;
        for (Permission permission : required) {
            for (String verb : List.of("create", "patch")) {
                if ("namespaces".equals(permission.resource()) && "patch".equals(verb)) {
                    continue;
                }
                SelfSubjectAccessReview review = new SelfSubjectAccessReviewBuilder().withNewSpec().withNewResourceAttributes()
                        .withGroup(permission.group()).withResource(permission.resource()).withVerb(verb)
                        .withNamespace(permission.namespaced() ? NS : null).endResourceAttributes().endSpec().build();
                SelfSubjectAccessReview answer = read(result, "selfsubjectaccessreviews.authorization.k8s.io（安装权限）",
                        () -> client.authorization().v1().selfSubjectAccessReview().create(review));
                if (answer == null || answer.getStatus() == null || answer.getStatus().getAllowed() == null) {
                    result.setPrerequisitesAccess(result.getMissingPermissions().isEmpty() ? "UNKNOWN" : "DENIED");
                    return;
                }
                SubjectAccessReviewStatus status = answer.getStatus();
                String scope = verb + " " + permission.resource() + (permission.group().isEmpty() ? "" : "." + permission.group())
                        + (permission.namespaced() ? "（gpu-operator）" : "（集群）");
                if (Boolean.TRUE.equals(status.getAllowed())) {
                    continue;
                }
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

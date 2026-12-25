package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import io.fabric8.kubernetes.api.model.authorization.v1.SelfSubjectAccessReviewBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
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

    public GpuOperatorPreflightDTO inspect(String clusterId) {
        var result = new GpuOperatorPreflightDTO();
        var listed = read(result, "list nodes（集群）", () -> nodes.list(null, null));
        GpuRuntimeInventory.collect(result, client, clusterId, listed);
        result.setNamespacePolicy(read(result, "get namespaces/gpu-operator", () -> {
            var namespace = client.namespaces().withName(NS).get();
            if (namespace == null) {
                return "ABSENT";
            }
            var label = namespace.getMetadata().getLabels().get("pod-security.kubernetes.io/enforce");
            return label == null ? "UNLABELED" : label.toUpperCase(Locale.ROOT);
        }));
        if (result.getNamespacePolicy() == null) {
            result.setNamespacePolicy("UNKNOWN");
        }
        var policy = read(result, "list clusterpolicies.nvidia.com", () -> {
            try {
                var context = new CustomResourceDefinitionContext.Builder()
                        .withGroup("nvidia.com").withVersion("v1").withPlural("clusterpolicies")
                        .withKind("ClusterPolicy").withScope("Cluster").build();
                return !client.genericKubernetesResources(context).list().getItems().isEmpty();
            } catch (KubernetesClientException e) {
                if (e.getCode()==404) {
                    return false;
                }
                throw e;
            }
        });
        result.setAllocationConflict(Boolean.TRUE.equals(policy) || result.isAllocationConflict());
        var api = read(result,"resource.k8s.io/v1",() -> client.getApiResources("resource.k8s.io/v1"));
        var version = Pattern.compile("^v?1[.](\\d+)").matcher(Objects.toString(result.getKubernetesVersion(),""));
        result.setDraAvailable(version.find() && Integer.parseInt(version.group(1))>=36 && api!=null
                && api.getResources().stream().map(r -> r.getName()).collect(Collectors.toSet())
                .containsAll(List.of("deviceclasses","resourceslices","resourceclaims")));
        checkPermissions(result);
        GpuInstallationChecks.inspect(client, result);
        return result;
    }

    private record Permission(String group, String resource, boolean namespaced) {}

    private void checkPermissions(GpuOperatorPreflightDTO result) {
        // Authorization reviews are evaluated by the API server and never persisted.
        var required = new ArrayList<>(List.of(new Permission("", "secrets", true),
                new Permission("resource.k8s.io","deviceclasses",false), new Permission("apps", "deployments", true), new Permission("apiextensions.k8s.io", "customresourcedefinitions", false),
                new Permission("rbac.authorization.k8s.io", "clusterroles", false),
                new Permission("rbac.authorization.k8s.io", "clusterrolebindings", false)));
        if ("ABSENT".equals(result.getNamespacePolicy())) {
            required.add(new Permission("", "namespaces", false));
        }
        boolean complete = true;
        for (var permission : required) {
            for (var verb : List.of("create", "patch")) {
                if ("namespaces".equals(permission.resource()) && "patch".equals(verb)) {
                    continue;
                }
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

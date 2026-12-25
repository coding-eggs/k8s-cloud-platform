package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Optional evidence for the administrator preflight. No access to host files or persistent probes. */
final class GpuInstallationChecks {
    private static final String NS = GpuOperatorPolicy.CODE;
    // Limit the fan-out of the admin status call. Missing observations never count as success.
    private static final int MAX_KUBELETS = 8;
    private static final Pattern FEATURE = Pattern.compile(
            "^kubernetes_feature_enabled\\{(?:[^}]*,\\s*)?name=\"DRAExtendedResource\"(?:,[^}]*)?}\\s+([01])(?:\\.0+)?(?:\\s+\\d+)?$");

    private GpuInstallationChecks() {}

    static void inspect(KubernetesClient client, GpuOperatorPreflightDTO result) {
        if (!result.isDraAvailable() || result.isAllocationConflict()) {
            return;
        }
        CompletableFuture<Boolean> api = feature(client, "metrics");
        Map<String, CompletableFuture<Boolean>> kubelets = new LinkedHashMap<>();
        result.getNodes().stream().filter(GpuOperatorPolicy::isGpuTarget)
                .map(GpuOperatorPreflightDTO.NodeEvidence::getName)
                .filter(name -> name != null && name.matches("[a-z0-9][a-z0-9.-]*"))
                .distinct().sorted().limit(MAX_KUBELETS)
                .forEach(name -> kubelets.put(name, feature(client, "api/v1/nodes/" + name + "/proxy/metrics")));

        result.setPrivilegedPodCheck(privilegedPod(client, result.getNamespacePolicy()));
        result.setApiServerDraExtendedResource(api.join());
        kubelets.forEach((name, future) -> {
            Boolean enabled = future.join();
            if (enabled != null) {
                result.getKubeletDraExtendedResource().put(name, enabled);
            }
        });
    }

    private static CompletableFuture<Boolean> feature(KubernetesClient client, String path) {
        HttpClient http = client.getHttpClient();
        String base = client.getMasterUrl().toExternalForm();
        HttpRequest request = http.newHttpRequestBuilder().uri(base + (base.endsWith("/") ? "" : "/") + path)
                .header("Accept", "text/plain").timeout(2, TimeUnit.SECONDS).build();
        return http.sendAsync(request, String.class).orTimeout(2, TimeUnit.SECONDS)
                .thenApply(response -> response.isSuccessful() ? parseFeature(response.body()) : null)
                .exceptionally(error -> null);
    }

    static Boolean parseFeature(String metrics) {
        if (metrics == null) {
            return null;
        }
        return metrics.lines().filter(line -> line.startsWith("kubernetes_feature_enabled{"))
                .map(FEATURE::matcher).filter(m -> m.matches()).map(m -> "1".equals(m.group(1)))
                .findFirst().orElse(null);
    }

    private static String privilegedPod(KubernetesClient client, String policy) {
        if ("ABSENT".equals(policy)) {
            return "PENDING";
        }
        if ("RESTRICTED".equals(policy) || "BASELINE".equals(policy)) {
            return "DENIED";
        }
        if (!"PRIVILEGED".equals(policy) && !"UNLABELED".equals(policy)) {
            return "UNKNOWN";
        }
        Pod pod = new PodBuilder().withNewMetadata().withNamespace(NS)
                .withGenerateName("gpu-operator-preflight-").endMetadata()
                .withNewSpec().withRestartPolicy("Never").withAutomountServiceAccountToken(false)
                .addNewContainer().withName("check").withImage("registry.k8s.io/pause:3.10.1")
                .withNewSecurityContext().withPrivileged(true).endSecurityContext()
                .endContainer().endSpec().build();
        try {
            Pod admitted = client.resource(pod).dryRun().create();
            if (admitted == null || admitted.getSpec() == null) {
                return "UNKNOWN";
            }
            boolean privileged = admitted.getSpec().getContainers().stream()
                    .anyMatch(c -> "check".equals(c.getName()) && c.getSecurityContext() != null
                            && Boolean.TRUE.equals(c.getSecurityContext().getPrivileged()));
            return privileged ? "PASSED" : "DENIED";
        } catch (KubernetesClientException error) {
            // A missing create permission or a blocked probe image does not establish the Pod security policy.
            String message = String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT);
            return (error.getCode() == 403 || error.getCode() == 400 || error.getCode() == 422)
                    && (message.contains("violates podsecurity") || message.contains("privileged"))
                    ? "DENIED" : "UNKNOWN";
        }
    }
}

package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Usage;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** 验证关联资源对证书的使用情况。 */
class CertificateUsageServiceTest {
    private static final String APPS = "/apis/apps/v1/namespaces/app/";
    private static final String BATCH = "/apis/batch/v1/namespaces/app/";
    private static final Map<String,String> PATHS = Map.of(
            "Deployment", APPS + "deployments", "StatefulSet", APPS + "statefulsets",
            "DaemonSet", APPS + "daemonsets", "ReplicaSet", APPS + "replicasets",
            "Job", BATCH + "jobs", "CronJob", BATCH + "cronjobs", "Pod", "/api/v1/namespaces/app/pods");
    private static final Map<String,String> APP = Map.of("platform.coding/app", "app-id",
            "platform.coding/app-node", "backend", "app.kubernetes.io/name", "not-the-id");
    private static final Map<String,Object> TLS = Map.of(
            "volumes", List.of(Map.of("name", "tls", "secret", Map.of("secretName", "serving-tls"))),
            "containers", List.of(Map.of("name", "api",
                    "volumeMounts", List.of(Map.of("name", "tls", "mountPath", "/tls")))));
    private final CertificateUsageService usage = new CertificateUsageService();
    private KubernetesApiFixture api;

    @BeforeEach void setUp() throws IOException {
        api = new KubernetesApiFixture();
        PATHS.keySet().forEach(this::list);
    }

    @AfterEach void close() { api.close(); }

    @Test void coversWorkloadTemplatesAndStandalonePodsWithoutDuplicatingGeneratedChildren() {
        for (String kind : PATHS.keySet()) {
            Map<String, Object> direct = Map.of("name", "work", "namespace", "app", "labels", APP);
            String owner = switch (kind) {
                case "Pod" -> "ReplicaSet";
                case "ReplicaSet" -> "Deployment";
                case "Job" -> "CronJob";
                default -> null;
            };
            if (owner == null) {
                list(kind, workload(kind, direct, TLS));
            }
            else {
                Map<String, Object> child = Map.of("name", "generated", "namespace", "app", "ownerReferences",
                        List.of(Map.of("kind", owner, "controller", true, "name", "work", "uid", "uid")));
                list(kind, workload(kind, direct, TLS), workload(kind, child, TLS));
            }
        }
        List<Usage> result = usage.find(api.client, "app", Set.of("serving-tls"));
        assertThat(result).extracting(Usage::kind).containsExactlyInAnyOrderElementsOf(PATHS.keySet());
        for (Usage row : result) {
            assertThat(row).isEqualTo(new Usage("serving-tls", row.kind(), "work", "app-id", "backend", "api", "/tls", false));
        }
    }

    @Test void onlyReportsMountedSecretsWithoutReturningTemplateOrInstanceValues() {
        Map<String, Object> projected = Map.of("name", "bundle", "projected", Map.of("sources", List.of(
                Map.of("secret", Map.of("name", "chain", "items", List.of(Map.of("key", "ca.crt", "path", "trust/ca.crt")))),
                Map.of("secret", Map.of("name", "other", "items", List.of(Map.of("key", "key", "path", "other/key")))),
                Map.of("configMap", Map.of("name", "public")))));
        Map<String, List<Map<String, Object>>> spec = Map.of("volumes", List.of(projected, Map.of("name", "unused", "secret", Map.of("secretName", "unused"))),
                "containers", List.of(Map.of("name", "main", "env", List.of(Map.of("name", "KEY", "value", "sensitive")),
                        "envFrom", List.of(Map.of("secretRef", Map.of("name", "env-only"))))),
                "initContainers", List.of(Map.of("name", "prepare", "volumeMounts",
                        List.of(Map.of("name", "bundle", "mountPath", "/ca", "subPath", "trust")))));
        Map<String, Map<String, ? extends Object>> template = Map.of("spec", spec, "metadata", Map.of("labels", APP));
        list("Deployment", Map.of("kind", "Deployment", "metadata", Map.of("namespace", "app", "name", "web"),
                "spec", Map.of("template", template)));
        assertThat(usage.find(api.client, "app", Set.of("unused", "env-only", "chain", "other")))
                .containsExactly(new Usage("chain", "Deployment", "web", "app-id", "backend", "prepare", "/ca", true));
    }

    @Test void rejectsCrossNamespaceAndFiltersUnrequestedSecretNames() {
        list("Pod", workload("Pod", Map.of("name", "outside", "namespace", "different"), TLS),
                workload("Pod", Map.of("name", "inside", "namespace", "app"), TLS));
        assertThat(usage.find(api.client, "app", Set.of("different-tls"))).isEmpty();
        assertThat(usage.find(api.client, "app", Set.of("serving-tls"))).containsExactly(
                new Usage("serving-tls", "Pod", "inside", null, null, "api", "/tls", false));
        KubernetesClient client = mock();
        assertThat(usage.find(client, "app", Set.of())).isEmpty();
        assertThatThrownBy(() -> usage.find(client, "", Set.of("serving-tls"))).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> usage.find(client, "app", Set.of("other/serving-tls"))).isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(client);
    }

    @Test void missingListPermissionNeverLooksLikeAnEmptyOrCompleteReport() {
        list("Deployment", workload("Deployment", Map.of("name", "web", "namespace", "app"), TLS));
        api.forbid(PATHS.get("CronJob"));
        assertThatThrownBy(() -> usage.find(api.client, "app", Set.of("serving-tls")))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("app").hasMessageContaining("cronjobs.batch list");
    }

    private void list(String kind, Object... items) {
        api.get(PATHS.get(kind), Map.of("kind", kind + "List", "apiVersion", version(kind), "items", List.of(items)));
    }

    private static Map<String,?> workload(String kind, Map<String,?> meta, Map<String,?> pod) {
        Map<String, ? extends Map<String, ? extends Map<String, ?>>> template = Map.of("template", Map.of("spec", pod));
        Object spec = switch (kind) {
            case "Pod" -> pod;
            case "CronJob" -> Map.of("jobTemplate", Map.of("spec", template));
            default -> template;
        };
        return Map.of("apiVersion", version(kind), "kind", kind, "metadata", meta, "spec", spec);
    }

    private static String version(String kind) {
        return switch (kind) {
            case "Pod" -> "v1";
            case "CronJob", "Job" -> "batch/v1";
            default -> "apps/v1";
        };
    }
}

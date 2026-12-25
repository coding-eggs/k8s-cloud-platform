package com.coding.k8sserver;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.PrometheusRuleDTO;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.NamespacedOperations;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证租户业务查询所需的集群资源访问权限。 */
class TenantBusinessRbacTest {
    private final TenantRbacRules rules = TenantRbacRules.installed();

    TenantBusinessRbacTest() throws IOException {}

    private KubernetesOperationsFactory factory(KubernetesApiFixture api) {
        KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
        when(clients.getTenantClient("cluster", "tenant")).thenReturn(api.client);
        return new KubernetesOperationsFactory(clients, mock(K8sClusterMapper.class), null, Duration.ofHours(24));
    }

    @Test
    void coldOverviewCanReadAllSevenListsUsingOnlyTheTenantClient() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            for (String resource : List.of("pods", "services", "resourcequotas", "persistentvolumeclaims")) {
                allowList(api, "", "v1", resource);
            }
            for (String resource : List.of("deployments", "statefulsets", "daemonsets")) {
                allowList(api, "apps", "v1", resource);
            }
            NamespaceSnapshotDTO snapshot =
                    factory(api).getNamespaceStatOperation("cluster", "tenant", false).row("movie");
            assertThat(snapshot.getStat().getNamespace()).isEqualTo("movie");
        }
    }

    private void allowList(KubernetesApiFixture api, String group, String version, String resource) {
        String prefix = group.isEmpty() ? "/api/" : "/apis/" + group + "/";
        String path = prefix + version + "/namespaces/movie/" + resource;
        if (rules.allows(group, resource, "list")) {
            api.get(path, Map.of("apiVersion", "v1", "kind", "List", "items", List.of()));
        } else {
            api.forbid(path);
        }
    }

    @Test
    void tenantCanListAndApplyAlertRulesInTheirNamespace() throws IOException {
        String group = "monitoring.coreos.com";
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            NamespacedOperations<PrometheusRuleDTO> operations = factory(api).<PrometheusRuleDTO>getNamespacedOperation(
                    ResourceType.PROMETHEUS_RULE, "cluster", "tenant");
            allowList(api, group, "v1", "prometheusrules");
            assertThat(operations.list("movie", null, null)).isEmpty();
            rules.require(group, "prometheusrules", "get", "create", "patch", "delete");
            PrometheusRuleDTO dto = new PrometheusRuleDTO();
            dto.setNamespace("movie");
            dto.setName("latency");
            String path = "/apis/monitoring.coreos.com/v1/namespaces/movie/prometheusrules/latency";
            api.write("PATCH", path, 201, Map.of("kind", "PrometheusRule", "apiVersion", group + "/v1",
                    "metadata", Map.of("namespace", "movie", "name", "latency"), "spec", Map.of("groups", List.of())));
            assertThat(operations.create(dto).getName()).isEqualTo("latency");
            assertThat(api.written("PATCH", path)).isNotBlank();
        }
    }

    @Test
    void tenantOperationsDoNotRequireAdministratorCredentials() {
        for (String r : List.of("configmaps", "secrets", "services", "persistentvolumeclaims")) {
            rules.require("", r, "list", "get", "create", "patch", "delete");
        }
        for (String r : List.of("deployments", "statefulsets", "daemonsets")) {
            rules.require("apps", r, "list", "get", "create", "patch", "delete");
        }
        for (String r : List.of("replicasets", "controllerrevisions")) {
            rules.require("apps", r, "list", "get");
        }
        rules.require("autoscaling", "horizontalpodautoscalers", "list", "get", "create", "patch", "delete");
        rules.require("batch", "jobs", "get", "list", "create", "delete");
        rules.require("", "pods", "get", "list", "delete");
        rules.require("", "pods/log", "get");
        rules.require("", "pods/exec", "create");
        rules.require("", "events", "list");
        rules.require("resource.k8s.io", "resourceclaims", "get");
        rules.require("snapshot.storage.k8s.io", "volumesnapshots", "list", "get", "create", "delete");
        rules.require("tekton.dev", "pipelineruns", "list", "get", "create", "delete");
        rules.require("tekton.dev", "taskruns", "list", "get");
        for (String r : List.of("servicemonitors", "podmonitors")) {
            rules.require("monitoring.coreos.com", r, "list", "get", "create", "patch", "delete");
        }
        for (String r : List.of("gateways", "httproutes", "grpcroutes", "tcproutes", "udproutes", "tlsroutes")) {
            rules.require("gateway.networking.k8s.io", r, "list", "get", "create", "patch", "delete");
        }
        rules.require("gateway.networking.k8s.io", "listenersets", "list", "get");
    }

    @Test
    void overviewAndDetailsCannotGrantAdministrativeWrites() {
        for (String verb : List.of("create", "update", "patch", "delete", "deletecollection")) {
            assertThat(rules.allows("", "resourcequotas", verb)).isFalse();
            assertThat(rules.allows("resource.k8s.io", "resourceclaims", verb)).isFalse();
            assertThat(rules.allows("gateway.networking.k8s.io", "listenersets", verb)).isFalse();
            assertThat(rules.allows("rbac.authorization.k8s.io", "rolebindings", verb)).isFalse();
        }
    }
}

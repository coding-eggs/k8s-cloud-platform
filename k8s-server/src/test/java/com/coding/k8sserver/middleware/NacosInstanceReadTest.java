package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证从现有集群资源读取 Nacos 实例。 */
class NacosInstanceReadTest {
    private static final String NAME = "mw-nacos-abc12345";
    private static final String CORE = "/api/v1/namespaces/demo/";
    private static final String APPS = "/apis/apps/v1/namespaces/demo/";

    @Test
    void chartInstanceUsesTenantResourcesWithoutLookingUpAnOperatorOrAdminRelease() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            MiddlewareClients clients = mock(MiddlewareClients.class);
            when(clients.namespaced("tenant", "c", "demo")).thenReturn(api.client);
            NacosChartInstaller chart = mock(NacosChartInstaller.class);
            MiddlewareInstanceService service = new MiddlewareInstanceService(clients, chart, List.of());
            Map<String, Map<String, ?>> workload =
                    Map.of("metadata", Map.of("name", NAME), "spec", Map.of("replicas", 1));
            api.get(APPS + "statefulsets/" + NAME, workload);
            api.get(APPS + "statefulsets", Map.of("items", List.of(workload)));
            api.get(APPS + "deployments", Map.of("items", List.of()));
            api.get(CORE + "pods", Map.of("items", List.of(Map.of("metadata", Map.of("name", NAME + "-0"),
                    "status", Map.of("phase", "Running", "conditions", List.of(Map.of("type", "Ready", "status", "True")))))));
            api.get(CORE + "persistentvolumeclaims", Map.of("items", List.of(
                    Map.of("metadata", Map.of("name", "data-" + NAME + "-0")),
                    Map.of("metadata", Map.of("name", "data-" + NAME + "-other-0")))));
            api.get(CORE + "services", Map.of("items", List.of(Map.of("metadata", Map.of("name", "nacos-cs")))));
            api.get(CORE + "secrets", Map.of("items", List.of()));
            api.get(CORE + "events", Map.of("items", List.of()));

            MiddlewareDetailRequestDTO detail = new MiddlewareDetailRequestDTO();
            detail.setCode("nacos");
            detail.setClusterId("c");
            detail.setTenantId("tenant");
            detail.setNamespace("demo");
            detail.setName(NAME);
            MiddlewareInstanceLiveDTO live = service.detail(detail);
            assertThat(live.getWarnings()).isEmpty();
            assertThat(live.getWorkloads()).extracting("name").containsExactly(NAME);
            assertThat(live.getPods()).extracting("name").containsExactly(NAME + "-0");
            assertThat(live.getPvcs()).extracting("name").containsExactly("data-" + NAME + "-0");
            assertThat(live.getServices()).extracting("name").containsExactly("nacos-cs");

            MiddlewareStatusRequestDTO status = new MiddlewareStatusRequestDTO();
            status.setCode("nacos");
            status.setClusterId("c");
            status.setTenantId("tenant");
            status.setNamespace("demo");
            status.setNames(List.of(NAME));
            assertThat(service.status(status)).extracting("status").containsExactly("READY");
            api.get(APPS + "statefulsets/" + NAME, Map.of("spec", Map.of("replicas", 3)));
            assertThat(service.status(status)).extracting("status").containsExactly("DEGRADED");
            api.forbid(APPS + "statefulsets/" + NAME);
            assertThatThrownBy(() -> service.status(status)).isInstanceOf(KubernetesClientException.class);
            verifyNoInteractions(chart);
        }
    }
}

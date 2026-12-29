package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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

    /** Nacos 创建、扩容和删除都先确定命名空间身份。普通扩容继续沿用 Chart 的拒绝路径。 */
    @Test
    void chartWritesUseTheOriginalBoundaries() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get(CORE + "resourcequotas", Map.of("items", List.of()));
            MiddlewareClients clients = mock(MiddlewareClients.class);
            when(clients.namespaced("tenant", "c", "demo")).thenReturn(api.client);
            NacosChartInstaller chart = mock(NacosChartInstaller.class);
            MiddlewareInstanceService service = new MiddlewareInstanceService(clients, chart, List.of());
            MiddlewareCreateRequestDTO create = new MiddlewareCreateRequestDTO();
            create.setClusterId("c");
            create.setCode("nacos");
            create.setNamespace("demo");
            create.setTenantId("tenant");
            create.setName(NAME);
            service.create(create);

            MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
            scale.setClusterId("c");
            scale.setCode("nacos");
            scale.setNamespace("demo");
            scale.setTenantId("tenant");
            scale.setName(NAME);
            doThrow(new IllegalStateException("scale rejected")).when(chart).scale("c", "nacos");
            assertThatThrownBy(() -> service.scale(scale)).hasMessage("scale rejected");

            MiddlewareDeleteRequestDTO delete = new MiddlewareDeleteRequestDTO();
            delete.setClusterId("c");
            delete.setCode("nacos");
            delete.setTenantId("tenant");
            delete.setNamespace("demo");
            delete.setName(NAME);
            delete.setKeepPvc(true);
            // 该实例没有采集资源。显式返回不存在，避免把测试桩的默认 405 当作已删除。
            String servicePath = CORE + "services/" + NAME + "-platform-metrics";
            String monitorPath = "/apis/monitoring.coreos.com/v1/namespaces/demo/servicemonitors/"
                    + NAME + "-platform-metrics";
            api.write("DELETE", servicePath, 404, Map.of("kind", "Status", "code", 404));
            api.write("DELETE", monitorPath, 404, Map.of("kind", "Status", "code", 404));
            service.delete(delete);
            InOrder order = inOrder(clients, chart);
            order.verify(clients).namespaced("tenant", "c", "demo");
            order.verify(chart).create(create);
            order.verify(clients).namespaced("tenant", "c", "demo");
            order.verify(chart).scale("c", "nacos");
            order.verify(clients).namespaced("tenant", "c", "demo");
            order.verify(chart).delete("c", "demo", NAME);
            order.verifyNoMoreInteractions();
        }
    }

    /** 卸载已确认但采集 Service 删除被拒时，必须让上游知道需要继续收尾。 */
    @Test
    void chartUninstallReportsRejectedMetricsCleanup() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            MiddlewareClients clients = mock(MiddlewareClients.class);
            when(clients.namespaced("tenant", "c", "demo")).thenReturn(api.client);
            NacosChartInstaller chart = mock(NacosChartInstaller.class);
            MiddlewareInstanceService service = new MiddlewareInstanceService(clients, chart, List.of());
            MiddlewareDeleteRequestDTO req = new MiddlewareDeleteRequestDTO();
            req.setClusterId("c");
            req.setCode("nacos");
            req.setTenantId("tenant");
            req.setNamespace("demo");
            req.setName(NAME);
            req.setKeepPvc(true);
            String monitor = "/apis/monitoring.coreos.com/v1/namespaces/demo/servicemonitors/" + NAME + "-platform-metrics";
            api.write("DELETE", monitor, 404, Map.of("kind", "Status", "code", 404));
            api.write("DELETE", CORE + "services/" + NAME + "-platform-metrics", 403,
                    Map.of("kind", "Status", "code", 403, "message", "private-response"));

            assertThatThrownBy(() -> service.delete(req)).isInstanceOf(CloudPlatformException.class)
                    .hasMessageContaining("清理未完成").hasMessageNotContaining("private-response");
            verify(chart).delete("c", "demo", NAME);
            assertThat(api.written("DELETE", monitor)).isNotNull();
            assertThat(api.written("DELETE", CORE + "persistentvolumeclaims")).isNull();
        }
    }

    /** 补开采集允许重放旧存储规格，升级失败时不能先写采集资源。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void chartUpgradePrecedesServiceMonitorAndCanReuseStorage(CapturedOutput output) throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            String discovery = "/apis/monitoring.coreos.com/v1";
            String metrics = NAME + "-platform-metrics";
            String monitor = discovery + "/namespaces/demo/servicemonitors/" + metrics;
            String servicePath = CORE + "services/" + metrics;
            api.get(discovery, Map.of("apiVersion", "v1", "kind", "APIResourceList",
                    "resources", List.of(Map.of("name", "servicemonitors"))));
            api.write("PATCH", servicePath, 200, Map.of("apiVersion", "v1", "kind", "Service"));
            api.write("PATCH", monitor, 200,
                    Map.of("apiVersion", "monitoring.coreos.com/v1", "kind", "ServiceMonitor"));
            MiddlewareClients clients = mock(MiddlewareClients.class);
            when(clients.namespaced("tenant", "c", "demo")).thenReturn(api.client);
            NacosChartInstaller chart = mock(NacosChartInstaller.class);
            MiddlewareInstanceService service = new MiddlewareInstanceService(clients, chart, List.of());
            MiddlewareScaleRequestDTO req = new MiddlewareScaleRequestDTO();
            req.setClusterId("c");
            req.setCode("nacos");
            req.setNamespace("demo");
            req.setTenantId("tenant");
            req.setName(NAME);
            req.setInstanceId("id");
            req.setStorageSize("8Gi");
            req.setMetricsEnabled(true);
            doThrow(new IllegalStateException("upgrade failed")).doNothing().when(chart).enableMetrics(req);

            assertThatThrownBy(() -> service.scale(req)).hasMessage("upgrade failed");
            assertThat(api.written("PATCH", servicePath)).isNull();
            assertThat(api.written("PATCH", monitor)).isNull();
            service.scale(req);
            assertThat(api.written("PATCH", servicePath)).contains("8848");
            assertThat(api.written("PATCH", monitor)).contains("/nacos/actuator/prometheus");

            // 采集写入被拒只回收本次已创建的 Service，不能将集群响应写进日志。
            api.write("PATCH", monitor, 403, Map.of("kind", "Status", "code", 403, "message", "private-monitor"));
            api.write("DELETE", servicePath, 404, Map.of("kind", "Status", "code", 404));
            service.scale(req);
            assertThat(api.written("DELETE", servicePath)).isNotNull();
            assertThat(output.getAll()).contains("采集资源").doesNotContain("private-monitor");
        }
    }

}

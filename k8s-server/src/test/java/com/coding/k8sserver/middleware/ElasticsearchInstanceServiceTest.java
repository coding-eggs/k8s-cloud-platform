package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 通过 Fabric8 访问本地 API，区分附属资源未部署、权限不足和主实例读取失败。 */
class ElasticsearchInstanceServiceTest {
    private static final String NAME = "mw-es-demo";
    private static final String ES = "/apis/elasticsearch.k8s.elastic.co/v1/namespaces/demo/elasticsearches/" + NAME;
    private static final String KIBANA = "/apis/kibana.k8s.elastic.co/v1/namespaces/demo/kibanas/" + NAME;
    private static final String CORE = "/api/v1/namespaces/demo/";
    private static final String MONITORING = "/apis/monitoring.coreos.com/v1";
    private static final Map<String, Object> ES_CR = Map.of(
            "apiVersion", "elasticsearch.k8s.elastic.co/v1", "kind", "Elasticsearch",
            "metadata", Map.of("name", NAME, "namespace", "demo"),
            "spec", Map.of("version", "9.5.0", "nodeSets", List.of(Map.of("name", "default", "count", 1))));
    private static final Map<String, Object> KIBANA_CR = Map.of(
            "apiVersion", "kibana.k8s.elastic.co/v1", "kind", "Kibana",
            "metadata", Map.of("name", NAME, "namespace", "demo"));

    private KubernetesApiFixture api;
    private MiddlewareInstanceService service;

    @BeforeEach
    void setUp() throws IOException {
        api = new KubernetesApiFixture();
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        when(access.resolveNamespacedAccessOrPlatform("tenant", "c", "demo"))
                .thenReturn(new ResourceAccessResolver.AccessContext("tenant", false));
        KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
        when(clients.getTenantClient("c", "tenant")).thenReturn(api.client);
        service = new MiddlewareInstanceService(new MiddlewareClients(access, clients), null, List.of(new ElasticsearchMiddlewareAdapter()));
        api.get(ES, ES_CR);
    }

    @AfterEach
    void close() {
        api.close();
    }

    private MiddlewareDetailRequestDTO detailRequest() {
        MiddlewareDetailRequestDTO req = new MiddlewareDetailRequestDTO();
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setTenantId("tenant");
        req.setName(NAME);
        req.setCode("elasticsearch");
        return req;
    }

    private MiddlewareScaleRequestDTO editRequest() {
        MiddlewareScaleRequestDTO req = new MiddlewareScaleRequestDTO();
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setTenantId("tenant");
        req.setName(NAME);
        req.setCode("elasticsearch");
        return req;
    }

    @Test
    void creationChecksQuotaUsingTheSameTenantCredentialsAsTheInstance() {
        MiddlewareCreateRequestDTO request = new MiddlewareCreateRequestDTO();
        request.setCode("elasticsearch");
        request.setClusterId("c");
        request.setNamespace("demo");
        request.setTenantId("tenant");
        request.setName(NAME);
        api.forbid(CORE + "resourcequotas");
        assertThatThrownBy(() -> service.create(request)).isInstanceOfSatisfying(
                KubernetesClientException.class, e -> assertThat(e.getCode()).isEqualTo(403));
    }

    @Test
    void forbiddenKibanaKeepsElasticsearchAndItsPods() {
        api.forbid(KIBANA);
        api.get(CORE + "pods", Map.of("apiVersion", "v1", "kind", "PodList", "items",
                List.of(Map.of("metadata", Map.of("name", NAME + "-es-default-0")))));
        MiddlewareInstanceLiveDTO live = service.detail(detailRequest());
        assertThat(live.getKind()).isEqualTo("Elasticsearch");
        assertThat(live.getYaml()).contains("9.5.0");
        assertThat(live.getPods()).extracting("name").containsExactly(NAME + "-es-default-0");
        assertThat(live.getRelatedCrs()).isEmpty();
        assertThat(live.getUnreadableRelatedKinds()).containsExactly("Kibana");
        assertThat(live.getWarnings()).anySatisfy(w -> assertThat(w).contains("kibana.k8s.elastic.co/kibanas", "get"));
    }

    @Test
    void missingKibanaIsDifferentFromUnreadableKibana() {
        MiddlewareInstanceLiveDTO live = service.detail(detailRequest());
        assertThat(live.getKind()).isEqualTo("Elasticsearch");
        assertThat(live.getRelatedCrs()).isEmpty();
        assertThat(live.getUnreadableRelatedKinds()).isEmpty();
        assertThat(live.getWarnings()).noneMatch(w -> w.contains("Kibana"));
        api.get(KIBANA, KIBANA_CR);
        assertThat(service.detail(detailRequest()).getRelatedCrs()).extracting("kind").containsExactly("Kibana");
    }

    @Test
    void mainResourceAccessFailureIsStillReported() {
        api.forbid(ES);
        api.get(KIBANA, KIBANA_CR);
        assertThatThrownBy(() -> service.detail(detailRequest())).isInstanceOfSatisfying(
                KubernetesClientException.class, e -> assertThat(e.getCode()).isEqualTo(403));
    }

    @Test
    void orphanKibanaCannotReplaceMissingElasticsearch() {
        api.absent(ES);
        api.get(KIBANA, KIBANA_CR);
        MiddlewareInstanceLiveDTO live = service.detail(detailRequest());
        assertThat(live.getKind()).isNull();
        assertThat(live.getRelatedCrs()).extracting("kind").containsExactly("Kibana");
        MiddlewareStatusRequestDTO status = new MiddlewareStatusRequestDTO();
        status.setTenantId("tenant");
        status.setClusterId("c");
        status.setNamespace("demo");
        status.setCode("elasticsearch");
        status.setNames(List.of(NAME));
        assertThat(service.status(status)).extracting("status").containsExactly("FAILED");
    }

    @Test
    void ordinaryScaleDoesNotRequireKibanaAccess() {
        api.forbid(KIBANA);
        api.write("PATCH", ES, 200, ES_CR);
        MiddlewareScaleRequestDTO req = editRequest();
        req.setReplicas(3);
        service.scale(req);
        assertThat(api.written("PATCH", ES)).containsPattern("count[\"]?\\s*:\\s*3");
        assertThat(api.written("PATCH", KIBANA)).isNull();
        assertThat(api.written("DELETE", KIBANA)).isNull();
    }

    @Test
    void explicitKibanaChangesStillUseTenantPermissions() {
        MiddlewareScaleRequestDTO req = editRequest();
        req.setKibana(true);
        api.forbid(KIBANA);
        assertThatThrownBy(() -> service.scale(req)).isInstanceOfSatisfying(
                KubernetesClientException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        api.absent(KIBANA);
        api.write("PATCH", KIBANA, 200, KIBANA_CR);
        service.scale(req);
        assertThat(api.written("PATCH", KIBANA)).contains("elasticsearchRef", NAME);
        api.get(KIBANA, KIBANA_CR);
        api.write("DELETE", KIBANA, 200, KIBANA_CR);
        req.setKibana(false);
        service.scale(req);
        assertThat(api.written("DELETE", KIBANA)).isNotNull();
        assertThat(api.written("PATCH", ES)).isNull();
        assertThat(api.written("DELETE", ES)).isNull();
    }

    @Test
    void deletingTheInstanceStillCleansUpKibana() {
        MiddlewareDeleteRequestDTO req = new MiddlewareDeleteRequestDTO();
        req.setTenantId("tenant");
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setCode("elasticsearch");
        req.setName(NAME);
        req.setKeepPvc(true);
        api.write("DELETE", ES, 200, ES_CR);
        api.write("DELETE", KIBANA, 200, KIBANA_CR);
        service.delete(req);
        assertThat(api.written("DELETE", ES)).isNotNull();
        assertThat(api.written("DELETE", KIBANA)).isNotNull();
    }

    @Test
    void missingServiceMonitorBlocksBeforeCreatingOrUpdatingAnyResources() {
        api.get(MONITORING, Map.of("kind", "APIResourceList", "apiVersion", "v1",
                "groupVersion", "monitoring.coreos.com/v1", "resources", List.of()));
        MiddlewareScaleRequestDTO edit = editRequest();
        edit.setMetricsEnabled(true);
        assertThatThrownBy(() -> service.scale(edit)).hasMessageContaining("ServiceMonitor API");
        MiddlewareCreateRequestDTO create = new MiddlewareCreateRequestDTO();
        create.setClusterId("c");
        create.setNamespace("demo");
        create.setTenantId("tenant");
        create.setName(NAME);
        create.setCode("elasticsearch");
        create.setMetricsEnabled(true);
        assertThatThrownBy(() -> service.create(create)).hasMessageContaining("ServiceMonitor API");
        assertThat(api.written("PATCH", ES)).isNull();
    }

    @Test
    void enablingMetricsUsesDiscoveryWithoutReadingClusterCrdsOrKibana() {
        api.forbid(KIBANA);
        api.forbid("/apis/apiextensions.k8s.io/v1/customresourcedefinitions/servicemonitors.monitoring.coreos.com");
        api.get(MONITORING, Map.of("kind", "APIResourceList", "apiVersion", "v1",
                "groupVersion", "monitoring.coreos.com/v1",
                "resources", List.of(Map.of("name", "servicemonitors", "kind", "ServiceMonitor", "namespaced", true))));
        api.write("PATCH", ES, 200, ES_CR);
        String monitors = MONITORING + "/namespaces/demo/servicemonitors";
        api.post(CORE + "services", Map.of("apiVersion", "v1", "kind", "Service"));
        api.post(monitors, Map.of("apiVersion", "monitoring.coreos.com/v1", "kind", "ServiceMonitor"));
        MiddlewareScaleRequestDTO req = editRequest();
        req.setMetricsEnabled(true);
        service.scale(req);
        assertThat(api.written("PATCH", ES)).contains("elasticsearch-exporter");
        assertThat(api.posted(monitors)).contains(NAME + "-platform-metrics");
    }

    /** R01-F09 的旧行为。主 CR 删除被拒后仍继续删除附属资源，当前调用不会把拒绝抛给 API。 */
    @Test
    void mainDeletionRejectionDoesNotStopAccessoryCleanup() {
        MiddlewareDeleteRequestDTO req = new MiddlewareDeleteRequestDTO();
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setTenantId("tenant");
        req.setName(NAME);
        req.setCode("elasticsearch");
        req.setKeepPvc(true);
        api.write("DELETE", ES, 403, Map.of("kind", "Status", "code", 403, "reason", "Forbidden"));
        api.write("DELETE", KIBANA, 200, KIBANA_CR);
        service.delete(req);
        assertThat(api.written("DELETE", ES)).isNotNull();
        assertThat(api.written("DELETE", KIBANA)).isNotNull();
    }

    /** R01-F10 的旧行为。只提交 IK 不符合现有扩容字段判断，不会触发主 CR 更新。 */
    @Test
    void onlyIkSkipsTheMainPatch() {
        MiddlewareScaleRequestDTO req = editRequest();
        req.setIk(true);
        api.write("PATCH", ES, 200, ES_CR);
        service.scale(req);
        assertThat(api.written("PATCH", ES)).isNull();
        assertThat(api.written("PATCH", KIBANA)).isNull();
    }
}

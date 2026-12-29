package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewarePasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** 通过实例公共入口核对各 Operator 的资源、状态及部分写入后的清理顺序。 */
class OperatorLifecycleTest {
    private static final String CORE = "/api/v1/namespaces/demo/";
    private static final String REDIS = "/apis/redis.redis.opstreelabs.in/v1beta2/namespaces/demo/";
    private static final String MONITORING = "/apis/monitoring.coreos.com/v1";
    private static final String NAME = "mw-demo";
    private static final Map<String, Object> DENIED = Map.of(
            "apiVersion", "v1", "kind", "Status", "code", 403, "reason", "Forbidden");
    private final List<MiddlewareAdapter> adapters = List.of(new RedisMiddlewareAdapter(), new MysqlMiddlewareAdapter(),
            new PostgresqlMiddlewareAdapter(), new RabbitmqMiddlewareAdapter(), new ElasticsearchMiddlewareAdapter(),
            new MilvusMiddlewareAdapter(), new KafkaMiddlewareAdapter());
    private final List<String> writes = new CopyOnWriteArrayList<>();
    private KubernetesApiFixture api;
    private MiddlewareInstanceService service;

    @BeforeEach
    void setUp() throws IOException {
        api = new KubernetesApiFixture();
        MiddlewareClients clients = mock(MiddlewareClients.class);
        when(clients.namespaced("tenant", "c", "demo")).thenReturn(api.client);
        service = new MiddlewareInstanceService(clients, null, adapters);
        api.get(CORE + "resourcequotas", Map.of("apiVersion", "v1", "kind", "ResourceQuotaList", "items", List.of()));
        api.get(CORE + "pods", Map.of("apiVersion", "v1", "kind", "PodList", "items", List.of()));
        api.post(CORE + "secrets", Map.of("apiVersion", "v1", "kind", "Secret"));
        api.afterWrite("POST", CORE + "secrets", () -> writes.add("Secret"));
    }

    @AfterEach
    void close() {
        api.close();
    }

    /** 每种形态都从公共入口建实例。验证资源提交顺序、首个主 CR 以及无 Pod 时的状态。 */
    @ParameterizedTest
    @CsvSource({
            "redis,STANDALONE,Secret Redis,Redis",
            "redis,SENTINEL,Secret RedisReplication RedisSentinel,RedisReplication",
            "redis,CLUSTER,Secret RedisCluster,RedisCluster",
            "mysql,SINGLE,PerconaServerMySQL,PerconaServerMySQL",
            "mysql,CLUSTER,PerconaServerMySQL,PerconaServerMySQL",
            "postgresql,SINGLE,Cluster,Cluster", "postgresql,HA,Cluster,Cluster",
            "rabbitmq,SINGLE,RabbitmqCluster,RabbitmqCluster", "rabbitmq,CLUSTER,RabbitmqCluster,RabbitmqCluster",
            "elasticsearch,CLUSTER,Elasticsearch Kibana,Elasticsearch",
            "kafka,CLUSTER,KafkaNodePool Kafka,KafkaNodePool",
            "milvus,STANDALONE,Secret Secret Milvus,Milvus",
            "milvus,CLUSTER,Secret Secret Milvus,Milvus"
    })
    void createReadAndStatus(String code, String mode, String order, String mainKind) {
        MiddlewareCreateRequestDTO req = request(code, mode);
        // 预设当次关联的资源响应，断言独立列出每个产品应写入的种类和顺序。
        MiddlewareAdapter adapter = adapters.stream().filter(a -> code.equals(a.code())).findFirst().orElseThrow();
        for (MiddlewareAdapter.CrSpec spec : adapter.buildCreate(req)) {
            acceptResource(spec);
        }
        service.create(req);
        assertThat(writes).containsExactly(order.split(" "));

        MiddlewareDetailRequestDTO detail = new MiddlewareDetailRequestDTO();
        detail.setClusterId("c");
        detail.setNamespace("demo");
        detail.setTenantId("tenant");
        detail.setInstanceId("id");
        detail.setName(NAME);
        detail.setCode(code);
        MiddlewareInstanceLiveDTO live = service.detail(detail);
        assertThat(live.getKind()).isEqualTo(mainKind);

        MiddlewareStatusRequestDTO status = new MiddlewareStatusRequestDTO();
        status.setClusterId("c");
        status.setNamespace("demo");
        status.setTenantId("tenant");
        status.setCode(code);
        status.setNames(List.of(NAME, "missing"));
        // 先保留新建实例等待 Pod 的状态，后面的缺失实例仍按请求顺序报告失败。
        List<MiddlewareStatusResultDTO> result = service.status(status);
        assertThat(result).extracting(MiddlewareStatusResultDTO::getName).containsExactly(NAME, "missing");
        // 附属 Kibana 已创建但还没有健康状态时，ES 仍按原规则降级。
        String expected = "elasticsearch".equals(code) ? "DEGRADED" : "CREATING";
        assertThat(result).extracting(MiddlewareStatusResultDTO::getStatus).containsExactly(expected, "FAILED");
    }

    /** Redis 哨兵的第二个 CR 创建失败，只撤销已经写入的主资源及初始口令。 */
    @Test
    void sentinelFailureRollsBackReplicationAndCredentials() {
        String replication = REDIS + "redisreplications/" + NAME;
        String sentinel = REDIS + "redissentinels/" + NAME;
        String secret = CORE + "secrets/" + NAME + "-credentials";
        MiddlewareCreateRequestDTO req = request("redis", "SENTINEL");
        acceptResource(new RedisMiddlewareAdapter().buildCreate(req).getFirst());
        api.write("PATCH", sentinel, 403, DENIED);
        acceptDelete(replication, "replication");
        acceptDelete(secret, "credentials");

        assertThatThrownBy(() -> service.create(req)).isInstanceOfSatisfying(
                KubernetesClientException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThat(writes).containsExactly("Secret", "RedisReplication", "delete replication", "delete credentials");
        assertThat(api.written("DELETE", sentinel)).isNull();
    }

    /** Milvus 主 CR 被拒后要清理本次写入的两个 Secret，原始异常仍上抛。 */
    @Test
    void milvusFailureCleansStorageBeforeAuth() {
        api.write("PATCH", "/apis/milvus.io/v1beta1/namespaces/demo/milvuses/" + NAME, 403, DENIED);
        acceptDelete(CORE + "secrets/" + NAME + "-milvus-storage", "storage");
        acceptDelete(CORE + "secrets/" + NAME + "-milvus-auth", "auth");
        MiddlewareCreateRequestDTO req = request("milvus", "CLUSTER");

        assertThatThrownBy(() -> service.create(req)).isInstanceOfSatisfying(
                KubernetesClientException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThat(writes).containsExactly("Secret", "Secret", "delete storage", "delete auth");
    }

    /** ServiceMonitor 写入失败只撤回先写入的采集 Service，保留已成功创建的实例。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void monitoringFailureKeepsInstanceAndCredentials(CapturedOutput output) {
        String metricsName = NAME + "-platform-metrics";
        String servicePath = CORE + "services/" + metricsName;
        String monitorPath = MONITORING + "/namespaces/demo/servicemonitors/" + metricsName;
        api.get(MONITORING, Map.of("kind", "APIResourceList", "apiVersion", "v1",
                "groupVersion", "monitoring.coreos.com/v1",
                "resources", List.of(Map.of("name", "servicemonitors", "kind", "ServiceMonitor", "namespaced", true))));
        MiddlewareCreateRequestDTO req = request("redis", "STANDALONE");
        req.setMetricsEnabled(true);
        acceptResource(new RedisMiddlewareAdapter().buildCreate(req).getFirst());
        api.write("PATCH", servicePath, 200, Map.of("apiVersion", "v1", "kind", "Service"));
        api.afterWrite("PATCH", servicePath, () -> writes.add("Service"));
        api.write("PATCH", monitorPath, 403, Map.of("kind", "Status", "code", 403, "message", "private-monitor"));
        acceptDelete(servicePath, "Service");

        service.create(req);

        assertThat(output.getAll()).contains("采集资源").doesNotContain("private-monitor");
        assertThat(api.written("PATCH", monitorPath)).isNotNull();
        assertThat(writes).containsExactly("Secret", "Redis", "Service", "delete Service");
        assertThat(api.written("DELETE", REDIS + "redis/" + NAME)).isNull();
        assertThat(api.written("DELETE", CORE + "secrets/" + NAME + "-credentials")).isNull();
    }

    private void acceptResource(MiddlewareAdapter.CrSpec spec) {
        CustomResourceDefinitionContext context = spec.context();
        String path = "/apis/" + context.getGroup() + "/" + context.getVersion()
                + "/namespaces/demo/" + context.getPlural() + "/" + NAME;
        api.write("PATCH", path, 200, spec.resource());
        // 使用回调记录真实写入顺序，并且只允许读取已成功写入的对象。
        api.afterWrite("PATCH", path, () -> {
            writes.add(spec.resource().getKind());
            api.get(path, spec.resource());
        });
    }

    private void acceptDelete(String path, String label) {
        api.write("DELETE", path, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
        api.afterWrite("DELETE", path, () -> writes.add("delete " + label));
    }

    private static MiddlewareCreateRequestDTO request(String code, String mode) {
        MiddlewareCreateRequestDTO req = new MiddlewareCreateRequestDTO();
        req.setCode(code);
        req.setMode(mode);
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setInstanceId("id");
        req.setTenantId("tenant");
        req.setName(NAME);
        req.setPassword("example-password");
        req.setKibana(true);
        req.setStorageSize("20Gi");
        req.setLocalStorageSize("10Gi");
        req.setObjectStorageType("CUSTOM");
        req.setObjectStorageEndpoint("storage.test:9000");
        req.setObjectStorageBucket("vectors");
        req.setObjectStorageAccessKey("example-access");
        req.setObjectStorageSecretKey("example-secret");
        req.setAuthEnabled(true);
        return req;
    }

    /** R01-F09 主资源删除被拒时，两种保留策略均不得继续清理。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectedMainDeleteStopsCleanup(boolean keepPvc) {
        String main = "/apis/milvus.io/v1beta1/namespaces/demo/milvuses/" + NAME;
        String storage = CORE + "secrets/" + NAME + "-milvus-storage";
        String auth = CORE + "secrets/" + NAME + "-milvus-auth";
        api.write("DELETE", main, 403, DENIED);
        acceptDelete(CORE + "persistentvolumeclaims", "volumes");
        acceptDelete(storage, "storage");
        acceptDelete(auth, "auth");
        MiddlewareDeleteRequestDTO req = deleteRequest("milvus", keepPvc);

        assertThatThrownBy(() -> service.delete(req)).isInstanceOfSatisfying(
                KubernetesClientException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThat(api.written("DELETE", main)).isNotNull();
        assertThat(writes).isEmpty();
    }

    /** 附属资源清理失败仍尝试后续对象，反馈未完成，不能将集群原始响应返回或写日志。 */
    @ParameterizedTest
    @ValueSource(strings = {"storage", "auth", "monitor", "service"})
    @ExtendWith(OutputCaptureExtension.class)
    void partialDeleteIsReportedAndCanResume(String rejected, CapturedOutput output) {
        String main = "/apis/milvus.io/v1beta1/namespaces/demo/milvuses/" + NAME;
        String metrics = NAME + "-platform-metrics";
        Map<String, String> paths = Map.of(
                "storage", CORE + "secrets/" + NAME + "-milvus-storage",
                "auth", CORE + "secrets/" + NAME + "-milvus-auth",
                "monitor", MONITORING + "/namespaces/demo/servicemonitors/" + metrics,
                "service", CORE + "services/" + metrics);
        acceptDelete(main, "instance");
        acceptDelete(CORE + "persistentvolumeclaims", "volumes");
        paths.forEach((key, path) -> acceptDelete(path, key));
        api.write("DELETE", paths.get(rejected), 403, Map.of(
                "apiVersion", "v1", "kind", "Status", "code", 403, "message", "private-response"));
        MiddlewareDeleteRequestDTO req = deleteRequest("milvus", false);

        assertThatThrownBy(() -> service.delete(req)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("清理未完成").hasMessageNotContaining("private-response");
        assertThat(writes).startsWith("delete instance").contains("delete volumes");
        paths.values().forEach(path -> assertThat(api.written("DELETE", path)).isNotNull());
        assertThat(output.getAll()).contains("清理", "403").doesNotContain("private-response");

        // 已经删除的主资源和附属资源重放返回 404，允许单独收尾上次失败的那项。
        absentOnDelete(main);
        paths.values().forEach(this::absentOnDelete);
        acceptDelete(paths.get(rejected), rejected);
        writes.clear();
        service.delete(req);
        assertThat(writes).containsExactlyInAnyOrder("delete volumes", "delete " + rejected);
    }

    /** 保留数据时仍报告采集清理失败，但不会因清理重试触碰 PVC 或两种凭据。 */
    @Test
    void retainingStorageStillReportsFailedMetricsCleanup() {
        acceptDelete("/apis/milvus.io/v1beta1/namespaces/demo/milvuses/" + NAME, "instance");
        String metrics = NAME + "-platform-metrics";
        api.write("DELETE", MONITORING + "/namespaces/demo/servicemonitors/" + metrics, 403, DENIED);
        acceptDelete(CORE + "services/" + metrics, "service");

        assertThatThrownBy(() -> service.delete(deleteRequest("milvus", true)))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("清理未完成");
        assertThat(writes).containsExactly("delete instance", "delete service");
        assertThat(api.written("DELETE", CORE + "persistentvolumeclaims")).isNull();
        assertThat(api.written("DELETE", CORE + "secrets/" + NAME + "-milvus-storage")).isNull();
        assertThat(api.written("DELETE", CORE + "secrets/" + NAME + "-milvus-auth")).isNull();
    }

    /** 创建失败后的补偿只记录脱敏诊断，不得覆盖最初的拒绝原因。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedRollbackDoesNotMaskCreateFailure(CapturedOutput output) {
        api.write("PATCH", "/apis/milvus.io/v1beta1/namespaces/demo/milvuses/" + NAME, 403, DENIED);
        api.write("DELETE", CORE + "secrets/" + NAME + "-milvus-storage", 409, Map.of(
                "apiVersion", "v1", "kind", "Status", "code", 409, "message", "private-response"));
        acceptDelete(CORE + "secrets/" + NAME + "-milvus-auth", "auth");

        assertThatThrownBy(() -> service.create(request("milvus", "CLUSTER")))
                .isInstanceOfSatisfying(KubernetesClientException.class, error -> assertThat(error.getCode()).isEqualTo(403));
        assertThat(writes).containsExactly("Secret", "Secret", "delete auth");
        assertThat(output.getAll()).contains("Secret", "409").doesNotContain("private-response", "example-secret");
    }

    private void absentOnDelete(String path) {
        api.write("DELETE", path, 404, Map.of(
                "apiVersion", "v1", "kind", "Status", "code", 404, "reason", "NotFound"));
    }

    /** 客户端未拿到 HTTP 状态码时同样不能报清理成功，异常中可能包含凭据和请求地址。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unavailableClientCannotConfirmSecretDeletion(CapturedOutput output) {
        KubernetesClient disconnected = mock(KubernetesClient.class);
        when(disconnected.secrets()).thenThrow(new IllegalStateException("private-client-detail"));

        assertThat(MiddlewareResources.deleteSecretQuietly(disconnected, "demo", "private-secret")).isFalse();
        assertThat(output.getAll()).contains("Secret", "IllegalStateException")
                .doesNotContain("private-client-detail", "private-secret");
    }

    private MiddlewareDeleteRequestDTO deleteRequest(String code, boolean keepPvc) {
        MiddlewareDeleteRequestDTO req = new MiddlewareDeleteRequestDTO();
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setTenantId("tenant");
        req.setName(NAME);
        req.setInstanceId("id");
        req.setCode(code);
        req.setKeepPvc(keepPvc);
        return req;
    }

    /** 从集群凭据取旧口令。Milvus 拒绝时不改 Secret，成功后才回写。 */
    @Test
    void passwordIsWrittenOnlyAfterMilvusAcceptsIt() {
        MiddlewarePasswordRequestDTO req = new MiddlewarePasswordRequestDTO();
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setTenantId("tenant");
        req.setName(NAME);
        req.setInstanceId("id");
        req.setNewPassword("example-new");
        api.get(CORE + "secrets/" + NAME + "-milvus-auth", Map.of("apiVersion", "v1", "kind", "Secret",
                "data", Map.of("password", "b2xk")));
        try (MockedStatic<MilvusPasswordClient> password = mockStatic(MilvusPasswordClient.class)) {
            password.when(() -> MilvusPasswordClient.update("http://" + NAME + "-milvus.demo.svc:19530",
                            "root", "old", "example-new"))
                    .thenThrow(new IllegalStateException("rejected")).thenAnswer(invocation -> {
                        writes.add("accepted");
                        return null;
                    });
            assertThatThrownBy(() -> service.changePassword(req)).hasMessage("rejected");
            assertThat(writes).isEmpty();
            service.changePassword(req);
            assertThat(writes).containsExactly("accepted", "Secret");
        }
    }

}

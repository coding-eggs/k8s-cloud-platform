package com.coding.k8sserver.controllers.cluster;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.HarborExternalSecretsRequestDTO;
import com.coding.common.models.k8s.dto.HarborSecretsRequestDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.OtelEsSecretRequestDTO;
import com.coding.common.models.k8s.dto.OtelServiceMonitorRequestDTO;
import com.coding.common.models.k8s.dto.OtelTelemetryRequestDTO;
import com.coding.common.models.k8s.dto.OtelTelemetryStateDTO;
import com.coding.common.models.k8s.dto.PlatformAlertingRequestDTO;
import com.coding.common.models.k8s.dto.SeaweedAdminSecretRequestDTO;
import com.coding.common.models.k8s.dto.TempoObjstoreRequestDTO;
import com.coding.common.models.k8s.dto.ThanosObjstoreRequestDTO;
import com.coding.common.models.k8s.dto.TlsSecretRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ChartImageCatalogService;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.install.CalicoLifecycle;
import com.coding.k8sserver.components.install.ComponentReleaseInstaller;
import com.coding.k8sserver.components.install.HarborLifecycle;
import com.coding.k8sserver.components.install.IstioLifecycle;
import com.coding.k8sserver.components.install.LonghornLifecycle;
import com.coding.k8sserver.components.install.OtelLifecycle;
import com.coding.k8sserver.components.install.PrometheusLifecycle;
import com.coding.k8sserver.components.install.SeaweedLifecycle;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.api.model.apps.StatefulSetList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 覆盖组件安装辅助端点，校验平台访问边界及写入集群的实际资源。 */
class ComponentInstallEndpointTest {

    private static final String NS = "/api/v1/namespaces/monitor";
    private static final String SECRETS = NS + "/secrets/";
    private static final String CRDS = "/apis/apiextensions.k8s.io/v1/customresourcedefinitions/";
    private static final String TELEMETRY = "/apis/telemetry.istio.io/v1/namespaces/monitor/telemetries/trace";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ComponentReleaseInstaller installer = mock(ComponentReleaseInstaller.class);
    private final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    private final ChartImageCatalogService images = mock(ChartImageCatalogService.class);
    private final KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
    private final ComponentInstallController endpoint = new ComponentInstallController(installer, access, images,
            new CalicoLifecycle(factory), new LonghornLifecycle(factory), new PrometheusLifecycle(factory),
            new SeaweedLifecycle(factory), new HarborLifecycle(factory), new IstioLifecycle(factory),
            new OtelLifecycle(factory));

    /** 枚举控制器的读写端点，新加的组件端点也必须先验证目标集群。 */
    static Stream<Method> endpoints() {
        return Arrays.stream(ComponentInstallController.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(GetMapping.class)
                        || method.isAnnotationPresent(PostMapping.class));
    }

    /** 即便表单不完整，越权时也不能先校验业务字段、读取管理凭据或调用安装器。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("endpoints")
    void rejectsOtherClustersBeforeAnyComponentAction(Method method) throws Exception {
        IllegalStateException denied = new IllegalStateException("denied");
        doThrow(denied).when(access).assertClusterAccess("c1");
        // GET 使用集群参数，POST 只填写集群标识，其他字段保持空值。
        Object[] args = requestArguments(method);

        assertThatThrownBy(() -> method.invoke(endpoint, args)).hasCauseReference(denied);
        verify(access).assertClusterAccess("c1");
        verifyNoInteractions(factory, installer, images);
    }

    private static Object[] requestArguments(Method method) throws Exception {
        Class<?> type = method.getParameterTypes()[0];
        if (type == String.class) {
            Object[] args = new Object[method.getParameterCount()];
            args[0] = "c1";
            return args;
        }
        if (type == LonghornPlan.Probe.class) {
            return new Object[]{new LonghornPlan.Probe("c1", null, null, null)};
        }
        Object request = type.getDeclaredConstructor().newInstance();
        type.getMethod("setClusterId", String.class).invoke(request, "c1");
        return new Object[]{request};
    }

    /** 通过集群检查后，缺少必填参数仍应由原端点对应的组件拒绝。 */
    @ParameterizedTest
    @CsvSource({
            "platformAlerting,平台告警联动参数不完整",
            "thanosObjstore,Thanos 对象存储参数不完整",
            "seaweedAdminSecret,SeaweedFS admin Secret 参数不完整",
            "harborSecrets,Harbor Secret 参数不完整",
            "harborAdminPassword,Harbor Secret 参数不完整",
            "harborExternalSecrets,Harbor 外部依赖参数不完整",
            "tlsSecret,证书 Secret 参数不完整",
            "istioHttps,缺少 Istio 应用网关 HTTPS 证书配置",
            "externalGateway,external-gateway 参数不完整",
            "tempoObjstore,Tempo 对象存储参数不完整",
            "otelEsSecret,ES 凭证参数不完整",
            "otelServiceMonitor,缺少命名空间",
            "otelTelemetry,Telemetry 参数不完整"
    })
    void incompleteFormKeepsTheComponentError(String name, String expected) throws Exception {
        Method method = endpoints().filter(item -> item.getName().equals(name)).findFirst().orElseThrow();
        Object[] args = requestArguments(method);

        assertThatThrownBy(() -> method.invoke(endpoint, args))
                .hasCauseInstanceOf(CloudPlatformException.class).cause().hasMessageContaining(expected);
        verify(access).assertClusterAccess("c1");
        verifyNoInteractions(factory, installer, images);
    }

    /** 已完整初始化的两个管理台都必须保留原口令。 */
    @Test
    void existingHarborAndSeaweedCredentialsAreNeverRotated() throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            api.get(SECRETS + "registry", secret("registry", "HARBOR_ADMIN_PASSWORD", "secretKey"));
            api.get(SECRETS + "admin", secret("admin", "username", "password"));
            // 即使集群允许写入，已有完整凭据也不能被重新生成的值覆盖。
            api.write("PATCH", SECRETS + "registry", 200, new Secret());
            api.write("PATCH", SECRETS + "admin", 200, new Secret());
            SeaweedAdminSecretRequestDTO admin = new SeaweedAdminSecretRequestDTO();
            admin.setClusterId("c1");
            admin.setNamespace("monitor");
            admin.setSecretName("admin");

            endpoint.harborSecrets(registry());
            endpoint.seaweedAdminSecret(admin);

            assertThat(api.written("PATCH", SECRETS + "registry")).isNull();
            assertThat(api.written("PATCH", SECRETS + "admin")).isNull();
        }
    }

    /** 已有 Harbor Core 时丢失管理密钥不能重新生成，否则会与数据库不一致。 */
    @Test
    void initializedHarborRejectsMissingSecret() throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            api.get(NS, Map.of("kind", "Namespace", "apiVersion", "v1", "metadata", Map.of("name", "monitor")));
            api.get("/apis/apps/v1/namespaces/monitor/deployments/harbor-core", new Deployment());

            assertThatThrownBy(() -> endpoint.harborSecrets(registry()))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("Harbor 已初始化");
            assertThat(api.written("PATCH", SECRETS + "registry")).isNull();
        }
    }

    /** 首次安装要先准备命名空间，再按 PostgreSQL、Redis 的顺序分别处理口令。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void externalDatabaseFailureStopsRedisAndSuccessfulWritesKeepTheirKeys(boolean missingPassword) throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            api.write("PATCH", NS, 200, Map.of("kind", "Namespace", "apiVersion", "v1"));
            api.write("PATCH", SECRETS + "db", 200, new Secret());
            api.write("PATCH", SECRETS + "cache", 200, new Secret());
            HarborExternalSecretsRequestDTO req = new HarborExternalSecretsRequestDTO();
            req.setClusterId("c1");
            req.setNamespace("monitor");
            req.setDatabaseExternal(true);
            req.setDatabaseSecretName("db");
            req.setRedisExternal(true);
            req.setRedisSecretName("cache");
            req.setRedisUsername("user");
            req.setRedisPassword("test-cache");
            if (missingPassword) {
                assertThatThrownBy(() -> endpoint.harborExternalSecrets(req))
                        .hasMessageContaining("外部数据库口令为空且 Secret 不存在");
                assertThat(api.written("PATCH", SECRETS + "cache")).isNull();
                return;
            }
            req.setDatabasePassword("test-db");
            endpoint.harborExternalSecrets(req);

            assertThat(api.written("PATCH", NS)).isNotNull();
            assertThat(stringData(api, "db").path("password").asString()).isEqualTo("test-db");
            assertThat(stringData(api, "cache").path("REDIS_USERNAME").asString()).isEqualTo("user");
            assertThat(stringData(api, "cache").path("REDIS_PASSWORD").asString()).isEqualTo("test-cache");
        }
    }

    /** 直接传入凭据与引用来源 Secret 都必须得到 Tempo 约定的两个键。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void tempoTranslatesBothCredentialSources(boolean direct) throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            api.write("PATCH", SECRETS + "tempo", 200, new Secret());
            emptyConsumers(api);
            TempoObjstoreRequestDTO req = new TempoObjstoreRequestDTO();
            req.setClusterId("c1");
            req.setTargetNamespace("monitor");
            req.setTargetSecretName("tempo");
            if (direct) {
                req.setAccessKey("test-access-key");
                req.setSecretKey("test-secret-key");
            } else {
                req.setNamespace("monitor");
                req.setSecretName("origin");
                api.get(SECRETS + "origin", secret("origin", "access-key", "secret-key"));
            }

            endpoint.tempoObjstore(req);

            JsonNode data = stringData(api, "tempo");
            assertThat(data.path("MINIO_ACCESS_KEY").asString()).isEqualTo("test-access-key");
            assertThat(data.path("MINIO_SECRET_KEY").asString()).isEqualTo("test-secret-key");
        }
    }

    /** Thanos 与 Tempo 共享来源 Secret 读取规则，但写给 Thanos 的是 objstore.yml。 */
    @Test
    void thanosWritesConfigAndReportsRolloutFailureAfterTheWrite() throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            api.get(SECRETS + "origin", secret("origin", "accessKey", "secretKey"));
            api.write("PATCH", SECRETS + "thanos", 200, new Secret());
            // 凭据写入成功后故意拒绝列举消费者，不能把部分完成误报为成功。
            api.forbid("/apis/apps/v1/namespaces/monitor/statefulsets");
            ThanosObjstoreRequestDTO req = new ThanosObjstoreRequestDTO();
            req.setClusterId("c1");
            req.setNamespace("monitor");
            req.setSecretName("origin");
            req.setTargetNamespace("monitor");
            req.setTargetSecretName("thanos");
            req.setBucket("archive");
            req.setEndpoint("store:9000");

            assertThatThrownBy(() -> endpoint.thanosObjstore(req)).isInstanceOf(CloudPlatformException.class)
                    .hasMessageContaining("配置 Secret 已更新，但滚动消费方失败");
            assertThat(stringData(api, "thanos").path("objstore.yml").asString())
                    .contains("archive", "store:9000", "test-accessKey", "test-secretKey");
        }
    }

    /** 平台令牌和回调配置分别写入，AlertmanagerConfig 只引用令牌所在的 Secret。 */
    @Test
    void alertingKeepsTheTokenOutOfTheReceiver() throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            String config = "/apis/monitoring.coreos.com/v1alpha1/namespaces/monitor/"
                    + "alertmanagerconfigs/platform-webhook";
            api.write("PATCH", SECRETS + "platform-alert-token", 200, new Secret());
            api.write("PATCH", config, 200, Map.of("kind", "AlertmanagerConfig"));
            PlatformAlertingRequestDTO req = new PlatformAlertingRequestDTO();
            req.setClusterId("c1");
            req.setNamespace("monitor");
            req.setToken("test-alert-value");
            req.setWebhookUrl("https://example.invalid/alert");

            endpoint.platformAlerting(req);

            assertThat(stringData(api, "platform-alert-token").path("token").asString()).isEqualTo("test-alert-value");
            assertThat(api.written("PATCH", config)).contains("platform-alert-token", "https://example.invalid/alert")
                    .doesNotContain("test-alert-value");
        }
    }

    /** 采集端尚未创建时仍需把来源的用户名和口令复制到目标 Secret。 */
    @Test
    void esCredentialsAreCopiedBeforeCollectorExists() throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            api.get(SECRETS + "origin", secret("origin", "username", "password"));
            api.write("PATCH", SECRETS + "collector", 200, new Secret());
            OtelEsSecretRequestDTO req = new OtelEsSecretRequestDTO();
            req.setClusterId("c1");
            req.setNamespace("monitor");
            req.setSecretName("origin");
            req.setTargetNamespace("monitor");
            req.setTargetSecretName("collector");
            req.setCollectorName("gateway");

            endpoint.otelEsSecret(req);

            assertThat(stringData(api, "collector").path("username").asString()).isEqualTo("test-username");
            assertThat(stringData(api, "collector").path("password").asString()).isEqualTo("test-password");
        }
    }

    /** 监控 CRD 缺失时仅跳过采集规则，存在时写入本次安装的命名空间。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void serviceMonitorDependsOnAvailableCrd(boolean present) throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            String target = "/apis/monitoring.coreos.com/v1/namespaces/monitor/servicemonitors/platform-otel-gateway";
            if (present) {
                api.get(CRDS + "servicemonitors.monitoring.coreos.com", new CustomResourceDefinition());
                api.write("PATCH", target, 200, Map.of("kind", "ServiceMonitor"));
            }
            OtelServiceMonitorRequestDTO req = new OtelServiceMonitorRequestDTO();
            req.setClusterId("c1");
            req.setNamespace("monitor");

            assertThat(endpoint.otelServiceMonitor(req).getData()).isEqualTo(present);
            assertThat(api.written("PATCH", target) != null).isEqualTo(present);
        }
    }

    /** 追踪要求 CRD 可用，开启时检查采样率和网关，关闭时不要求网关仍在。 */
    @Test
    void telemetryChecksAvailabilityAndRestoresSampling() throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            OtelTelemetryRequestDTO req = new OtelTelemetryRequestDTO();
            req.setClusterId("c1");
            req.setNamespace("monitor");
            req.setName("trace");
            req.setGatewayName("ingress");
            req.setEnabled(true);
            req.setSamplingPercentage(0);

            // CRD 缺失时跳过，优先于开启状态下的采样率检查。
            assertThat(endpoint.otelTelemetry(req).getData()).isFalse();
            assertThat(endpoint.otelTelemetryState("c1", "monitor", "trace").getData().isEnabled()).isFalse();
            api.get(CRDS + "telemetries.telemetry.istio.io", new CustomResourceDefinition());
            assertThatThrownBy(() -> endpoint.otelTelemetry(req)).hasMessageContaining("采样率必须在");
            req.setSamplingPercentage(25);
            assertThat(endpoint.otelTelemetry(req).getData()).isFalse();

            String gateway = "/apis/gateway.networking.k8s.io/v1/namespaces/monitor/gateways/ingress";
            api.get(gateway, Map.of("kind", "Gateway"));
            api.write("PATCH", TELEMETRY, 200, Map.of("kind", "Telemetry"));
            assertThat(endpoint.otelTelemetry(req).getData()).isTrue();
            String written = api.written("PATCH", TELEMETRY);
            assertThat(written).as("网关可用时写入采样配置").isNotNull();
            // 用本次写入的资源作为查询结果，核对编辑回填与下发格式一致。
            api.get(TELEMETRY, JSON.readValue(written, Map.class));
            OtelTelemetryStateDTO state = endpoint.otelTelemetryState("c1", "monitor", "trace").getData();
            assertThat(state.isEnabled()).isTrue();
            assertThat(state.getSamplingPercentage()).isEqualTo(25);

            api.absent(gateway);
            api.write("DELETE", TELEMETRY, 200, Map.of("kind", "Status", "status", "Success"));
            req.setEnabled(false);
            assertThat(endpoint.otelTelemetry(req).getData()).isTrue();
            assertThat(api.written("DELETE", TELEMETRY)).isNotNull();
        }
    }

    /** Harbor 直连和网关模式都按给定位置写入 TLS Secret。 */
    @Test
    void tlsUsesTheRequestedNamespaceAndSecretName() throws Exception {
        try (KubernetesApiFixture api = cluster()) {
            String target = "/api/v1/namespaces/istio-system/secrets/harbor-tls";
            api.write("PATCH", target, 200, new Secret());
            TlsSecretRequestDTO req = new TlsSecretRequestDTO();
            req.setClusterId("c1");
            req.setNamespace("istio-system");
            req.setSecretName("harbor-tls");
            req.setCertPem("-----BEGIN CERTIFICATE-----\ntest\n-----END CERTIFICATE-----");
            req.setKeyPem("-----BEGIN PRIVATE KEY-----\ntest\n-----END PRIVATE KEY-----");

            endpoint.tlsSecret(req);

            assertThat(api.written("PATCH", target)).contains("kubernetes.io/tls", "tls.crt", "tls.key");
        }
    }

    private KubernetesApiFixture cluster() throws IOException {
        KubernetesApiFixture api = new KubernetesApiFixture();
        when(factory.getAdminClient("c1")).thenReturn(api.client);
        return api;
    }

    private static HarborSecretsRequestDTO registry() {
        HarborSecretsRequestDTO req = new HarborSecretsRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("monitor");
        req.setSecretName("registry");
        return req;
    }

    /** 来源 Secret 的 data 由 Kubernetes 按 Base64 编码，目标资源使用 stringData 提交。 */
    private static Secret secret(String name, String... keys) {
        SecretBuilder source = new SecretBuilder().withNewMetadata().withName(name).withNamespace("monitor")
                .endMetadata();
        for (String key : keys) {
            source.addToData(key, Base64.getEncoder().encodeToString(("test-" + key).getBytes(StandardCharsets.UTF_8)));
        }
        return source.build();
    }

    private static JsonNode stringData(KubernetesApiFixture api, String name) {
        String written = api.written("PATCH", SECRETS + name);
        assertThat(written).as("写入 Secret %s", name).isNotNull();
        return JSON.readTree(written).path("stringData");
    }

    /** 存储凭据更新后会查询两类消费方，首次安装时两个列表都为空。 */
    private static void emptyConsumers(KubernetesApiFixture api) {
        api.get("/apis/apps/v1/namespaces/monitor/statefulsets", new StatefulSetList());
        api.get("/apis/apps/v1/namespaces/monitor/deployments", new DeploymentList());
    }
}

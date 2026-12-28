package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 使用真实 Fabric8 客户端和本地 HTTP 服务核对共享入口的版本条件、冲突重试和监听归属。 */
class IstioLifecycleTest {
    private static final String NS = "istio-system";
    private static final String NAME = "external-gateway";
    private static final String CRD = "/apis/apiextensions.k8s.io/v1/customresourcedefinitions/"
            + ExternalGatewayObjects.CRD_NAME;
    private static final String SERVICE = "/api/v1/namespaces/istio-system/services/external-gateway";
    private static final String GATEWAYS = "/apis/gateway.networking.k8s.io/v1/namespaces/istio-system/gateways";
    private static final String PATH = GATEWAYS + "/" + NAME;
    private static final Map<String, Object> CONFLICT = Map.of(
            "kind", "Status", "apiVersion", "v1", "status", "Failure", "code", 409, "reason", "Conflict");

    private KubernetesApiFixture api;
    private IstioLifecycle istio;
    private KubernetesClientFactory factory;

    @BeforeEach
    void setUp() throws IOException {
        api = new KubernetesApiFixture();
        factory = mock(KubernetesClientFactory.class);
        when(factory.getAdminClient("demo")).thenReturn(api.client);
        istio = new IstioLifecycle(factory);
        api.get(CRD, Map.of("apiVersion", "apiextensions.k8s.io/v1", "kind", "CustomResourceDefinition",
                "metadata", Map.of("name", ExternalGatewayObjects.CRD_NAME)));
        service("TCP", 443);
        current("1", listener("web", 80, "HTTP"));
    }

    @AfterEach
    void close() {
        api.close();
    }

    private void service(String protocol, Object target) {
        api.get(SERVICE, Map.of("kind", "Service", "apiVersion", "v1", "metadata", Map.of("name", NAME),
                "spec", Map.of("ports", List.of(Map.of("port", 443, "targetPort", target, "protocol", protocol)))));
    }

    private GenericKubernetesResource current(String version, GatewayListenerDTO... listeners) {
        GenericKubernetesResource resource = ExternalGatewayObjects.build(NS, NAME, NAME, List.of(listeners));
        resource.getMetadata().setUid("gateway-id");
        resource.getMetadata().setResourceVersion(version);
        api.get(PATH, resource);
        api.write("PATCH", PATH, 200, resource);
        return resource;
    }

    private static GatewayListenerDTO listener(String name, int port, String protocol) {
        GatewayListenerDTO item = new GatewayListenerDTO();
        item.setName(name);
        item.setPort(port);
        item.setProtocol(protocol);
        return item;
    }

    private static GatewayListenerDTO harbor() {
        GatewayListenerDTO item = listener("harbor-https", 443, "HTTPS");
        item.setHostname("registry.example.org");
        item.setTlsSecret("harbor-tls");
        return item;
    }

    private static ExternalGatewayRequestDTO request(boolean merge, GatewayListenerDTO... listeners) {
        ExternalGatewayRequestDTO request = new ExternalGatewayRequestDTO();
        request.setClusterId("demo");
        request.setNamespace(NS);
        request.setName(NAME);
        request.setServiceName(NAME);
        request.setMerge(merge);
        request.setListeners(Arrays.asList(listeners));
        return request;
    }

    private void rejected(ExternalGatewayRequestDTO request) {
        assertThatThrownBy(() -> istio.externalGateway(request)).isInstanceOf(CloudPlatformException.class);
        assertThat(api.written("PATCH", PATH)).isNull();
        assertThat(api.written("DELETE", PATH)).isNull();
        assertThat(api.posted(GATEWAYS)).isNull();
    }

    private GenericKubernetesResource patched() {
        return api.client.getKubernetesSerialization().unmarshal(api.written("PATCH", PATH),
                GenericKubernetesResource.class);
    }

    /** 保留名只能由 Harbor 按固定的证书和入口协议维护。 */
    @Test
    void reservedNameCannotBeClaimedByIstioOrAnUnrelatedMerge() {
        rejected(request(false, harbor()));
        rejected(request(true, listener("harbor-https", 443, "TCP")));
        rejected(request(true, listener("web", 80, "HTTP")));
        GatewayListenerDTO wrongSecret = harbor();
        wrongSecret.setTlsSecret("another-certificate");
        rejected(request(true, wrongSecret));
    }

    @Test
    void nullElementFailsAsBusinessValidationEvenWithoutCrd() {
        api.absent(CRD);
        rejected(request(false, (GatewayListenerDTO) null));
        assertThat(istio.externalGateway(request(false, listener("http", 80, "HTTP")))).isFalse();
    }

    /** 不能先让 Helm 或执行面写入冲突的 TCP 和 HTTPS，再依赖控制器自行选取。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void conflictsAreDetectedAfterCombiningBothOwners(boolean merge) {
        GatewayListenerDTO tcp = listener("passthrough", 443, "TCP");
        current("2", merge ? tcp : harbor());
        rejected(request(merge, merge ? harbor() : tcp));
    }

    @Test
    void sameHostUnderDifferentNamesAndTooManyMergedListenersAreRejected() {
        GatewayListenerDTO other = harbor();
        other.setName("other");
        other.setHostname("REGISTRY.example.org");
        current("2", other);
        rejected(request(true, harbor()));
        current("3", IntStream.range(0, 64).mapToObj(i -> listener("port-" + i, 8000 + i, "TCP"))
                .toArray(GatewayListenerDTO[]::new));
        rejected(request(true, harbor()));
    }

    /** TCP 和 UDP 可共享端口，TLS 透传和指定 SNI 的 Harbor HTTPS 也可同时存在。 */
    @Test
    void compatibleProtocolsRemainValidAndCarryTheReadVersion() {
        current("42", harbor());
        assertThat(istio.externalGateway(request(false, listener("dns-tcp", 53, "TCP"),
                listener("dns-udp", 53, "UDP"), listener("https", 443, "tls")))).isTrue();
        assertThat(patched().getMetadata().getResourceVersion()).isEqualTo("42");
        assertThat(patched().getMetadata().getUid()).isEqualTo("gateway-id");
        assertThat(api.written("PATCH", PATH)).contains("dns-tcp", "dns-udp", "harbor-https", "Passthrough");
    }

    @Test
    void harborCannotUseMissingOrRemappedServiceOrCreateGatewayOnItsOwn() {
        service("TCP", 8443);
        rejected(request(true, harbor()));
        service("TCP", "https");
        rejected(request(true, harbor()));
        service("UDP", 443);
        rejected(request(true, harbor()));
        api.absent(SERVICE);
        rejected(request(true, harbor()));
        service("TCP", 443);
        api.absent(PATH);
        rejected(request(true, harbor()));
    }

    private static ExternalGatewayRequestDTO clear(boolean harbor) {
        ExternalGatewayRequestDTO request = request(harbor);
        request.setClearManagedListeners(true);
        return request;
    }

    /** 清理动作必须显式声明，缺字段和误指向其他资源都不能作为删除依据。 */
    @Test
    void cleanupRequiresAnExplicitEmptyListAndPlatformOwnership() {
        rejected(request(false));
        ExternalGatewayRequestDTO missing = clear(false);
        missing.setListeners(null);
        rejected(missing);
        ExternalGatewayRequestDTO noOwner = clear(false);
        noOwner.setMerge(null);
        rejected(noOwner);
        ExternalGatewayRequestDTO wrong = clear(false);
        wrong.setName("other");
        rejected(wrong);
        ExternalGatewayRequestDTO mixed = clear(true);
        mixed.setListeners(List.of(harbor()));
        rejected(mixed);
        GenericKubernetesResource foreign = current("2", harbor());
        foreign.getMetadata().setLabels(Map.of());
        api.get(PATH, foreign);
        rejected(clear(true));
        rejected(clear(false));
    }

    @Test
    void cleanupNeverAdoptsAnUnrecognizedReservedListener() {
        GatewayListenerDTO foreign = harbor();
        foreign.setTlsSecret("other-cert");
        current("7", foreign);
        rejected(clear(true));
        rejected(request(true, harbor()));
        rejected(request(false, listener("http", 80, "HTTP")));
    }

    /** Harbor 清理不能改动 Istio 的应用证书、其他端口或命名空间准入规则。 */
    @Test
    void leavingHarborRouteRemovesOnlyItsOwnListenerAndPreservesIstioSettings() {
        Map<String, String> labels = Map.of("ingress.platform.coding/ports", "true");
        GenericKubernetesResource gateway = ExternalGatewayObjects.buildWithSpecs(NS, NAME, NAME,
                ExternalGatewayObjects.listenerSpecs(List.of(listener("web", 80, "HTTP"), harbor())), labels);
        gateway.getMetadata().setUid("gateway-id");
        gateway.getMetadata().setResourceVersion("45");
        ExternalGatewayObjects.setApplicationHttps(gateway, AppGatewayHttps.DEFAULTS);
        api.get(PATH, gateway);
        api.absent(SERVICE);
        assertThat(istio.externalGateway(clear(true))).isTrue();
        GenericKubernetesResource remaining = patched();
        assertThat(remaining.getMetadata().getResourceVersion()).isEqualTo("45");
        assertThat(ExternalGatewayObjects.configuredHttps(remaining)).isEqualTo(AppGatewayHttps.DEFAULTS);
        assertThat(ExternalGatewayObjects.allowedListenerLabelsOf(remaining)).isEqualTo(labels);
        assertThat(api.written("PATCH", PATH)).contains("web").doesNotContain("harbor-https");
        assertThat(api.written("DELETE", PATH)).isNull();
        assertThat(api.written("DELETE", "/api/v1/namespaces/istio-system/secrets/harbor-tls")).isNull();
    }

    @Test
    void clearWithNoHarborListenerOrMissingGatewayIsIdempotent() {
        assertThat(istio.externalGateway(clear(true))).isTrue();
        api.absent(PATH);
        assertThat(istio.externalGateway(clear(true))).isTrue();
        assertThat(istio.externalGateway(clear(false))).isTrue();
        api.absent(CRD);
        assertThat(istio.externalGateway(clear(true))).isTrue();
        assertThat(api.written("PATCH", PATH)).isNull();
        assertThat(api.written("DELETE", PATH)).isNull();
    }

    /** 即使 Harbor 是唯一剩余监听，也不能由它删除启用应用端口池的父网关。 */
    @Test
    void harborCleanupCannotDeleteAGatewayWithApplicationPermissions() {
        GenericKubernetesResource gateway = ExternalGatewayObjects.buildWithSpecs(NS, NAME, NAME,
                ExternalGatewayObjects.listenerSpecs(List.of(harbor())), Map.of("pool", "enabled"));
        gateway.getMetadata().setUid("gateway-id");
        gateway.getMetadata().setResourceVersion("10");
        api.get(PATH, gateway);
        rejected(clear(true));
    }

    @Test
    void clearIstioPreservesHarborAndCannotRemoveApplicationGateway() {
        ExternalGatewayRequestDTO invalid = clear(false);
        invalid.setAllowedListenerLabels(Map.of("pool", "active"));
        rejected(invalid);
        invalid.setAllowedListenerLabels(null);
        invalid.setIstioHttps(AppGatewayHttps.DEFAULTS);
        rejected(invalid);
        current("72", listener("old", 80, "HTTP"), harbor());
        assertThat(istio.externalGateway(clear(false))).isTrue();
        assertThat(api.written("PATCH", PATH)).contains("harbor-https").doesNotContain("\"old\"");
        assertThat(api.written("DELETE", PATH)).isNull();
    }

    /** Gateway API 不接收空列表，只有最后一条平台监听退出时才带版本前提删除父资源。 */
    @Test
    void lastListenerDeletionRequiresTheReadVersion() {
        api.write("DELETE", PATH, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
        assertThat(istio.externalGateway(clear(false))).isTrue();
        assertThat(api.written("DELETE", PATH)).contains("preconditions", "\"resourceVersion\":\"1\"");
        assertThat(api.written("PATCH", PATH)).isNull();
    }

    @Test
    void deletionConflictSwitchesToUpdatingAfterHarborJoins() {
        api.write("DELETE", PATH, 409, CONFLICT);
        api.afterAttempt("DELETE", PATH, () -> current("8", listener("old", 80, "HTTP"), harbor()));
        assertThat(istio.externalGateway(clear(false))).isTrue();
        assertThat(patched().getMetadata().getResourceVersion()).isEqualTo("8");
        assertThat(api.written("PATCH", PATH)).contains("harbor-https").doesNotContain("\"old\"");
    }

    /** 网关在读取和写入之间被删除时，旧的 Harbor 合并必须带 UID，收到 409 后不能重建父资源。 */
    @Test
    void deletedGatewayCannotBeRecreatedByAnOldHarborWrite() {
        api.write("PATCH", PATH, 409, CONFLICT);
        api.afterAttempt("PATCH", PATH, () -> api.absent(PATH));
        assertThatThrownBy(() -> istio.externalGateway(request(true, harbor())))
                .isInstanceOf(CloudPlatformException.class);
        assertThat(patched().getMetadata().getUid()).isEqualTo("gateway-id");
        assertThat(api.posted(GATEWAYS)).isNull();
    }

    @Test
    void missingVersionOrUidNeverAllowsAnUnconditionalWrite() {
        GenericKubernetesResource incomplete = current("1", listener("web", 80, "HTTP"));
        incomplete.getMetadata().setUid(null);
        api.get(PATH, incomplete);
        rejected(request(true, harbor()));
        incomplete.getMetadata().setUid("gateway-id");
        incomplete.getMetadata().setResourceVersion(null);
        api.get(PATH, incomplete);
        rejected(clear(false));
    }

    /** 已存在的网关对首次创建参数 resourceVersion=0 返回字段级 422，其他参数错误不得重试。 */
    @Test
    void aCreateRaceCannotOverwriteTheNewGateway() {
        api.absent(PATH);
        api.write("PATCH", PATH, 422, invalidField("metadata.resourceVersion"));
        AtomicReference<String> first = new AtomicReference<>();
        api.afterAttempt("PATCH", PATH, () -> {
            first.compareAndSet(null, api.written("PATCH", PATH));
            current("2", harbor());
        });
        assertThat(istio.externalGateway(request(false, listener("web", 80, "HTTP")))).isTrue();
        assertThat(first.get()).contains("web", "\"resourceVersion\":\"0\"");

        assertThat(patched().getMetadata().getResourceVersion()).isEqualTo("2");
        assertThat(api.written("PATCH", PATH)).contains("harbor-https", "web");
    }

    private static Map<String, Object> invalidField(String field) {
        return Map.of("apiVersion", "v1", "kind", "Status", "code", 422, "reason", "Invalid",
                "details", Map.of("causes", List.of(Map.of("field", field, "reason", "FieldValueInvalid"))));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void otherValidationFailuresAreNeverRetried(boolean creating) {
        if (creating) {
            api.absent(PATH);
        }
        api.write("PATCH", PATH, 422, invalidField(creating ? "spec.listeners" : "metadata.resourceVersion"));
        AtomicInteger attempts = new AtomicInteger();
        api.afterAttempt("PATCH", PATH, attempts::incrementAndGet);
        assertThatThrownBy(() -> istio.externalGateway(request(false, listener("web", 80, "HTTP"))))
                .isInstanceOf(KubernetesClientException.class);
        assertThat(attempts.get()).isOne();
    }

    private static ComponentInstallRequestDTO deployment(String chart, List<GatewayListenerDTO> listeners,
                                                         Map<String, Object> servicePort) {
        ReleaseInstallSpecDTO release = new ReleaseInstallSpecDTO();
        release.setChartCode(chart);
        release.setReleaseName("harbor".equals(chart) ? "platform-harbor" : NAME);
        release.setNamespace("harbor".equals(chart) ? "harbor" : NS);
        release.setGatewayListeners(listeners);
        release.setValues(Map.of("service", Map.of("ports", List.of(servicePort))));
        ComponentInstallRequestDTO request = new ComponentInstallRequestDTO();
        request.setComponentCode("harbor".equals(chart) ? "harbor" : "istio");
        request.setClusterId("demo");
        request.setReleases(List.of(release));
        return request;
    }

    /** Istio 即将重建 Service，预检必须读本次计划值，不能依据当前仍可用的 443 放行。 */
    @Test
    void istioPreflightChecksPlannedPortsAgainstCurrentHarbor() {
        current("10", harbor());
        List<GatewayListenerDTO> listeners = List.of(listener("web", 80, "HTTP"));
        for (Map<String, Object> port : List.<Map<String, Object>>of(Map.of("port", 80),
                Map.of("port", 443, "targetPort", 8443), Map.of("port", 443, "protocol", "UDP"))) {
            assertThatThrownBy(() -> istio.preflight(deployment("istio-gateway", listeners, port)))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("443");
        }
        istio.preflight(deployment("istio-gateway", listeners, Map.of("port", 443)));
        api.absent(CRD);
        istio.preflight(deployment("istio-gateway", listeners, Map.of("port", 80)));
        assertThat(api.written("PATCH", PATH)).isNull();
    }

    @Test
    void harborPreflightChecksLivePortsAndExistingListeners() {
        HarborLifecycle lifecycle = new HarborLifecycle(factory);
        ComponentInstallRequestDTO release = deployment("harbor", List.of(harbor()), Map.of());
        service("TCP", 8443);
        assertThatThrownBy(() -> lifecycle.preflight(release)).isInstanceOf(CloudPlatformException.class);
        service("TCP", 443);
        current("2", listener("tcp", 443, "TCP"));
        assertThatThrownBy(() -> lifecycle.preflight(release)).isInstanceOf(CloudPlatformException.class);
        current("3", listener("tls", 443, "TLS"));
        lifecycle.preflight(release);
        assertThat(api.written("PATCH", PATH)).isNull();
    }

    /** 冲突后必须重读端口、证书和授权标签，旧请求不能覆盖刚完成的 Istio 更新。 */
    @Test
    void conflictRereadsVersionAndIstioConfigurationBeforeRetry() {
        api.write("PATCH", PATH, 409, CONFLICT);
        AppGatewayHttps.Settings https = new AppGatewayHttps.Settings("new.example.org", "new-cert");
        Map<String, String> labels = Map.of("ingress.platform.coding/ports", "true");
        AtomicInteger attempts = new AtomicInteger();
        api.afterAttempt("PATCH", PATH, () -> {
            attempts.incrementAndGet();
            GenericKubernetesResource latest = ExternalGatewayObjects.buildWithSpecs(NS, NAME, NAME,
                    ExternalGatewayObjects.listenerSpecs(List.of(listener("updated", 8080, "HTTP"))), labels);
            ExternalGatewayObjects.setApplicationHttps(latest, https);
            latest.getMetadata().setUid("new-id");
            latest.getMetadata().setResourceVersion("9");
            api.get(PATH, latest);
            api.write("PATCH", PATH, 200, latest);
        });
        assertThat(istio.externalGateway(request(true, harbor()))).isTrue();
        assertThat(attempts.get()).isEqualTo(2);
        GenericKubernetesResource result = patched();
        assertThat(result.getMetadata().getResourceVersion()).isEqualTo("9");
        assertThat(result.getMetadata().getUid()).isEqualTo("new-id");
        assertThat(ExternalGatewayObjects.configuredHttps(result)).isEqualTo(https);
        assertThat(ExternalGatewayObjects.allowedListenerLabelsOf(result)).isEqualTo(labels);
        assertThat(api.written("PATCH", PATH)).contains("updated", "harbor-https").doesNotContain("\"web\"");
    }

    @Test
    void retryRechecksNewConflictsBeforeTheSecondWrite() {
        api.write("PATCH", PATH, 409, CONFLICT);
        AtomicInteger attempts = new AtomicInteger();
        api.afterAttempt("PATCH", PATH, () -> {
            attempts.incrementAndGet();
            current("2", listener("tcp", 443, "TCP"));
        });
        assertThatThrownBy(() -> istio.externalGateway(request(true, harbor())))
                .isInstanceOf(CloudPlatformException.class);
        assertThat(attempts.get()).isOne();
    }

    @ParameterizedTest
    @ValueSource(ints = {409, 403})
    void onlyVersionConflictsAreRetriedAndAttemptsAreBounded(int code) {
        api.write("PATCH", PATH, code, Map.of("kind", "Status", "apiVersion", "v1", "code", code));
        AtomicInteger attempts = new AtomicInteger();
        api.afterAttempt("PATCH", PATH, attempts::incrementAndGet);
        assertThatThrownBy(() -> istio.externalGateway(request(true, harbor())))
                .isInstanceOf(KubernetesClientException.class);
        assertThat(attempts.get()).isEqualTo(code == 409 ? 3 : 1);
    }
}

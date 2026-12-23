package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.NodePortUseDTO;
import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareExposeMapper;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.PlatformMiddlewareExpose;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.CalicoInstallRequest;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.EsConfig;
import com.coding.platformapi.models.HarborInstallRequest;
import com.coding.platformapi.models.IstioHttpsInstallRequest;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.platformapi.models.OtelInstallRequest;
import com.coding.platformapi.models.SecretRef;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.platformapi.models.ObjectStorageBucketView;
import com.coding.platformapi.models.TempoStorageConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ComponentInstallServiceTest {

    private final PlatformComponentOperationMapper mapper = mock(PlatformComponentOperationMapper.class);
    private final K8sComponentClient client = mock(K8sComponentClient.class);
    private final ClusterService clusterService = mock(ClusterService.class);
    private final ClusterComponentService components = mock(ClusterComponentService.class);
    private final HarborRegistryService harborRegistry = mock(HarborRegistryService.class);
    private final ObjectStorageService objectStorage = mock(ObjectStorageService.class);
    private final TenantService tenantService = mock(TenantService.class);
    private final com.coding.platformapi.images.ImageRegistryService imageRegistry =
            mock(com.coding.platformapi.images.ImageRegistryService.class);
    private final com.coding.platformapi.k8s.K8sClient k8s =
            mock(com.coding.platformapi.k8s.K8sClient.class);
    private final IngressPortService ingressPorts = mock(IngressPortService.class);
    private final K8sAppClient appClient = mock();
    private final PlatformAppServiceMapper appServices = mock();
    private final PlatformMiddlewareExposeMapper middleware = mock();
    private final NodePortAllocator nodePorts = new NodePortAllocator(appClient, appServices, middleware);
    private final IngressListenerSync ingressListeners = mock(IngressListenerSync.class);
    private final StorageClassService storageClasses = mock(StorageClassService.class);
    private final com.coding.common.components.jwt.ComponentAuthorization authorization = mock();

    @BeforeEach
    void insertReturnsAnId() {
        // MyBatis 的 useGeneratedKeys 在真实 DB 上回填 id；mock 必须模拟这件事
        doAnswer(inv -> {
            inv.getArgument(0, PlatformComponentOperation.class).setId(1L);
            return 1;
        }).when(mapper).insert(any());
        // 默认：Harbor 的租户项目同步成功（单个用例要失败时再覆盖）
        // 默认：镜像仓库未配置 → 不改写（既有用例的期望值保持不变；要测改写时单独 stub）
        when(imageRegistry.resolve(anyString()))
                .thenReturn(com.coding.platformapi.images.ImageRegistry.OFFICIAL);
        when(harborRegistry.ensureAll(anyString(), anyString(),
                org.mockito.ArgumentMatchers.anyBoolean(),
                org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new HarborRegistryService.SyncResult("c1", "harbor.example.com",
                        List.of(), 0));
    }

    private ComponentInstallService service() {
        return service(new ComponentRecipeCatalog());
    }

    private ComponentInstallService service(ComponentRecipeCatalog catalog) {
        var service = new ComponentInstallService(mapper, client, catalog, clusterService, components,
                harborRegistry, objectStorage, tenantService, imageRegistry, k8s, ingressPorts, nodePorts, ingressListeners,
                authorization, storageClasses);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "alertGatewayUrls",
                "http://gateway:8090/api/alert/webhook,https://gateway.example/api/alert/webhook,http://prev:8090/api/alert/webhook");
        return service;
    }

    @Test
    void componentImagesReportTheSelectedRegistryGateWithoutRecheckingPerComponent() {
        var warning = new com.coding.platformapi.registry.HarborInstallLocator.Gate(null, "Harbor 部分就绪");
        var source = new com.coding.platformapi.images.ImageRegistryService.PlatformSource("管理集群 Harbor", warning);
        when(imageRegistry.platformSource("biz")).thenReturn(source);
        assertThat(service().platformImageSource("biz")).isEqualTo(source);
        verify(imageRegistry).platformSource("biz");
        verify(imageRegistry, never()).platformIssue("biz");
    }

    private com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO gpuPreflight() {
        var p = new com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO();
        p.setOperatorOwnership("ABSENT");
        p.setDraAvailable(true);
        p.setReleaseOwnership("ABSENT");
        p.setNfdOwnership("ABSENT");
        p.setPluginState("ABSENT");
        p.setDiscoveredGpuNodes(0);
        p.setReportedGpuNodes(0);
        p.setPrerequisitesAccess("ALLOWED");
        p.setNamespacePolicy("ABSENT");
        when(client.gpuPreflight("c1")).thenReturn(p);
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        return p;
    }

    private static GpuOperatorPreflightDTO.NodeEvidence gpuNode(String name, String runtime, String discovery) {
        var node = new GpuOperatorPreflightDTO.NodeEvidence();
        node.setName(name);
        node.setRuntime(runtime);
        node.setOs("linux");
        node.setDiscovery(discovery);
        return node;
    }

    @Test
    void longhornPlanIsSavedAndOnlyApprovedInputsCanReachTheAdapter() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        var plan = Map.of("nodes", List.of("node1", "node2"), "diskPath", "/mnt/longhorn", "replicas", 2, "reservedPercentage", 10);
        service().apply(new ComponentApplyRequest("c1", "longhorn", "INSTALL", null,
                Map.of("longhorn", plan, "persistence.defaultClass", true)), "admin");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> actual = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("longhorn"), eq("INSTALL"), actual.capture());
        var release = actual.getValue().getFirst();
        assertThat(release.getReleaseName()).isEqualTo("platform-longhorn");
        assertThat(release.getValues()).isEqualTo(Map.of("platformLonghorn", plan));
        var saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getValuesSnapshot()).contains("platformLonghorn", "/mnt/longhorn");
    }

    @Test
    void longhornRejectsRemovingNodesAndUnconfirmedUninstall() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        var previous = new PlatformComponentOperation();
        previous.setAction("INSTALL");
        previous.setValuesSnapshot("""
                {"platform-longhorn":{"platformLonghorn":{"nodes":["a","b"],"diskPath":"/mnt/lh","replicas":1,"reservedPercentage":10}}}
                """);
        when(mapper.selectLatestSuccess("c1", "longhorn")).thenReturn(previous);
        var svc = service();
        var plan = Map.of("nodes", List.of("a"), "diskPath", "/mnt/lh", "replicas", 1, "reservedPercentage", 10);
        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest("c1", "longhorn", "UPGRADE", null,
                Map.of("longhorn", plan)), "admin")).hasMessageContaining("只能增加");
        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest("c1", "longhorn", "UNINSTALL", null,
                Map.of()), "admin")).hasMessageContaining("确认");
        verify(mapper, never()).insert(any());
    }

    @Test
    void onlyDraWithExclusiveAllocationCanInstall() {
        var p = gpuPreflight();
        p.setDraAvailable(false);
        assertThat(GpuOperatorPolicy.helmBlock(p)).contains("DRA");
        p.setDraAvailable(true);
        p.setAllocationConflict(true);
        assertThat(GpuOperatorPolicy.helmBlock(p)).contains("GPUCluster");
        assertThat(GpuOperatorPolicy.reusable(p)).isFalse();
    }

    @Test
    void gpuExternalReuseRecordsEvidenceWithoutHelmAndBlocksDirectInstall() {
        var p = gpuPreflight();
        p.setPluginState("EXTERNAL");
        p.setReportedGpuNodes(1);
        var svc = service();
        var req = new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null, Map.of());
        assertThatThrownBy(() -> svc.apply(req, "admin")).hasMessageContaining("复用");
        req.setAction("REUSE");
        assertThat(svc.apply(req, "admin")).isEqualTo(1L);
        var saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getAction()).isEqualTo("REUSE");
        assertThat(saved.getValue().getToVersion()).isNull();
        assertThat(saved.getValue().getValuesSnapshot()).contains("__gpuPreflight", "EXTERNAL");
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void gpuPreflightFailsClosedForIncompleteScopeOrRestrictedNamespace() {
        var p = gpuPreflight();
        var req = new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null, Map.of());
        p.getUnknownScopes().add("list daemonsets");
        assertThatThrownBy(() -> service().apply(req, "admin")).hasMessageContaining("探测不完整");
        p.getUnknownScopes().clear();
        p.setNamespacePolicy("RESTRICTED");
        assertThatThrownBy(() -> service().apply(req, "admin")).hasMessageContaining("特权");
        verify(mapper, never()).insert(any());
    }

    @Test
    void gpuInstallOnMixedConsumerAndA100NodesReusesExternalNfdAndKeepsPerNodeDriverDetection() {
        var p = gpuPreflight();
        p.setNfdOwnership("EXTERNAL");
        var geforce = new com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.NodeEvidence();
        geforce.setName("rtx");
        geforce.setOs("linux");
        geforce.setRuntime("containerd://2.1.0");
        geforce.setProduct("NVIDIA-GeForce-RTX-4090");
        geforce.setDiscovery("DISCOVERED");
        var hostDriver = new com.coding.common.models.k8s.dto.NodeGpuDTO.Owner();
        hostDriver.setObserved("EXTERNAL");
        geforce.setDriver(hostDriver);
        var a100 = new com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.NodeEvidence();
        a100.setName("a100");
        a100.setOs("linux");
        a100.setRuntime("containerd://2.1.0");
        a100.setProduct("NVIDIA-A100-SXM4-80GB");
        a100.setDiscovery("DISCOVERED");
        geforce.setOsImage("Ubuntu 24.04");
        a100.setOsImage("Ubuntu 22.04");
        p.setNodes(List.of(geforce, a100));
        p.setDiscoveredGpuNodes(2);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        service().apply(new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null,
                Map.of()), "admin");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> actual = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("gpu-operator"), eq("INSTALL"), actual.capture());
        var values = actual.getValue().getFirst().getValues();
        assertThat(((Map<?,?>) values.get("driver")).get("enabled")).isEqualTo(true);
        assertThat(values.get("gpuCluster")).isEqualTo(Map.of("deployCR", true));
        assertThat(values.get("nfd")).isEqualTo(Map.of("enabled", false));
        assertThat(values).doesNotContainKeys("containerdConfig", "containerdSocket");
    }

    @Test
    void nodeWithDisabledDriverDoesNotConstrainOtherNodesDriverOsImage() {
        var p = gpuPreflight();
        var skipped = new com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.NodeEvidence();
        skipped.setName("geforce");
        skipped.setOs("linux");
        skipped.setRuntime("containerd://2.1");
        skipped.setDiscovery("DISCOVERED");
        skipped.setOsImage("Ubuntu 24.04");
        var driver = new com.coding.common.models.k8s.dto.NodeGpuDTO.Owner();
        driver.setExpected("NOT_DEPLOYED");
        skipped.setDriver(driver);
        skipped.setSkipDriver(true);
        var target = new com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.NodeEvidence();
        target.setName("a100");
        target.setOs("linux");
        target.setRuntime("containerd://2.1");
        target.setDiscovery("DISCOVERED");
        target.setOsImage("Ubuntu 22.04");
        p.setNodes(List.of(target, skipped));

        var values = Map.<String, Object>of("driver", Map.of("enabled", true,"nvidiaDriverCRD", Map.of("enabled",true)),
                "nfd", Map.of("enabled", true), "gpuCluster", Map.of("deployCR",true), "clusterPolicy", Map.of("deployCR",false));
        assertThat(com.coding.common.models.k8s.dto.GpuOperatorPolicy.valuesBlock(p, values)).isNull();
        skipped.setSkipDriver(false);
        assertThat(com.coding.common.models.k8s.dto.GpuOperatorPolicy.valuesBlock(p, values)).contains("OS");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void gpuReinstallRebuildsDraValuesFromEditableSettingsOnly(boolean previousSuccess) throws Exception {
        gpuPreflight(); // The old release has already been uninstalled.
        var previous = new PlatformComponentOperation();
        previous.setValuesSnapshot("""
                {"platform-gpu-operator":{
                  "driver":{"enabled":false,"version":"old-driver"},
                  "nfd":{"enabled":false},"toolkit":{"enabled":true},
                  "devicePlugin":{"enabled":true},"mig":{"strategy":"none"},"migManager":{"enabled":false},
                  "containerdConfig":"/old/config.toml","containerdSocket":"/old/containerd.sock",
                  "operator":{"upgradeCRD":true,"cleanupCRD":true}},
                 "__platform":{"imageSource":"PLATFORM"}}
                """);
        if (previousSuccess) when(mapper.selectLatestSuccess("c1", "gpu-operator")).thenReturn(previous);
        else when(mapper.selectLatestAttempt("c1", "gpu-operator")).thenReturn(previous);
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        service().apply(new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null,
                Map.of("nfd.enabled", true)), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("gpu-operator"), eq("INSTALL"), releases.capture());
        var spec = releases.getValue().getFirst();
        assertThat(spec.getImageRegistryHost()).isEqualTo(HARBOR_REGISTRY.host());
        var values = spec.getValues();
        assertThat(values).containsOnlyKeys("driver", "nfd", "gpuCluster", "clusterPolicy", "operator", "draDriver");
        assertThat(values.get("driver")).isEqualTo(Map.of("enabled", false,
                "nvidiaDriverCRD", Map.of("enabled", true, "deployDefaultCR", true)));
        assertThat(values.get("nfd")).isEqualTo(Map.of("enabled", true));
        assertThat(values.get("gpuCluster")).isEqualTo(Map.of("deployCR", true));
        assertThat(values.get("clusterPolicy")).isEqualTo(Map.of("deployCR", false));
        assertThat(values.get("operator")).isEqualTo(Map.of("upgradeCRD", true));
        var saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        assertThat(json.readTree(saved.getValue().getValuesSnapshot()).path("platform-gpu-operator"))
                .isEqualTo(json.valueToTree(values));
    }

    @Test
    void gpuUpgradeAndFailedInstallRetryKeepExplicitFalseValues() {
        var p = gpuPreflight();
        p.setReleaseOwnership("PLATFORM");
        p.setOperatorOwnership("PLATFORM");
        p.setNfdOwnership("EXTERNAL");
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        var last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"platform-gpu-operator":{"driver":{"enabled":false},"nfd":{"enabled":false}}}
                """);
        when(mapper.selectLatestSuccess("c1", "gpu-operator")).thenReturn(last, (PlatformComponentOperation) null);
        when(mapper.selectLatestAttempt("c1", "gpu-operator")).thenReturn(last);
        when(mapper.countAttempted("c1", "gpu-operator")).thenReturn(1);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        var svc = service();
        for (var action : List.of("UPGRADE", "INSTALL")) {
            svc.apply(new ComponentApplyRequest("c1", "gpu-operator", action, null, Map.of()), "admin");
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.forClass(List.class);
            verify(client, timeout(5000)).applyComponent(eq("c1"), eq("gpu-operator"), eq(action), releases.capture());
            // 旧版 GPU 快照没有镜像来源，升级和失败后重试都保留官方源。
            assertThat(releases.getValue().getFirst().getImageRegistryHost()).isNull();
            var values = releases.getValue().getFirst().getValues();
            assertThat(((Map<?,?>) values.get("driver")).get("enabled")).isEqualTo(false);
        assertThat(values.get("gpuCluster")).isEqualTo(Map.of("deployCR", true));
            assertThat(values.get("nfd")).isEqualTo(Map.of("enabled", false));
        }
    }

    @Test
    void applyRejectsWhenTheComponentHasNoRecipe() {
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "gateway-api", "INSTALL", null, Map.of());

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("尚未支持安装");
        verify(mapper, never()).insert(any());
    }

    @Test
    void istioOperationRecordsThePrimaryChartVersionNotGatewayApi() {
        // Istio 的第一个 release 是 Gateway API（1.6.2），组件本体是 istiod（1.31.3）。
        // mergeValues 重建 ReleaseSpec 时必须保留 primary 标记，否则操作记录会写成 1.6.2，
        // 页面此后一直显示「可升级」（2026-10-20 用户指出）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ArgumentCaptor<PlatformComponentOperation> inserted =
                ArgumentCaptor.forClass(PlatformComponentOperation.class);

        service().apply(new ComponentApplyRequest("c1", "istio", "INSTALL", null, Map.of()), "admin");

        verify(mapper).insert(inserted.capture());
        assertThat(inserted.getValue().getToVersion()).isEqualTo("1.31.3");
    }

    @Test
    void istioInstallCreatesTheExternalGatewayAndStripsListenerFieldsFromHelmValues() {
        // 组件负责建 external-gateway CR（并把 addresses 绑到 Service）；
        // 端口行里的 listener/tlsSecret 只给 Gateway 用，不能进 Helm 的 Service values
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);

        service().apply(new ComponentApplyRequest("c1", "istio", "INSTALL", null, Map.of()), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("istio"), eq("INSTALL"), specs.capture());
        ReleaseInstallSpecDTO gatewayRelease = specs.getValue().stream()
                .filter(r -> "external-gateway".equals(r.getReleaseName())).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> ports = (List<Map<String, Object>>)
                ((Map<String, Object>) gatewayRelease.getValues().get("service")).get("ports");
        // 前 3 行是端口表；其后是默认应用端口池 20000-20999 展开的 1000 行
        assertThat(ports).hasSize(3 + 1000);
        assertThat(ports.subList(0, 3)).extracting(p -> p.get("port")).containsExactly(15021, 80, 443);
        assertThat(ports.get(3)).containsEntry("name", "pool-20000").containsEntry("nodePort", 20000);
        assertThat(gatewayRelease.getValues()).doesNotContainKey("platform");
        assertThat(ports).allSatisfy(p -> assertThat(p).doesNotContainKeys("listener", "tlsSecret"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GatewayListenerDTO>> listeners = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).ensureExternalGateway(eq("c1"), eq("istio-system"),
                eq("external-gateway"), eq("external-gateway"), listeners.capture(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any());
        // 15021 仅 Service（不监听）；80 → HTTP；443 → TLS Passthrough
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getPort)
                .containsExactly(80, 443);
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getProtocol)
                .containsExactly("HTTP", "TLS");
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getTlsMode)
                .containsExactly(null, "Passthrough");
    }

    private ComponentApplyRequest istioRequest(IstioHttpsInstallRequest input) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        var req = new ComponentApplyRequest("c1", "istio", "EDIT", null, Map.of());
        req.setIstioHttps(input);
        return req;
    }

    private void previousIstioHttps() {
        var op = new PlatformComponentOperation();
        op.setValuesSnapshot("""
                {"__platform":{"istioHttps":{"hostname":"previous.example.com","secretName":"previous-tls"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(op);
    }

    @Test
    void allowsCertificateRenewalOnTheSameHostname() {
        var op = new PlatformComponentOperation();
        op.setValuesSnapshot("""
                {"__platform":{"istioHttps":{"hostname":"ackcp.cloud","secretName":"ackcp-cloud-tls"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(op);
        var req = istioRequest(new IstioHttpsInstallRequest(" ACKCP.CLOUD ", "ackcp-cloud-tls", CRT_PEM, KEY_PEM));
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(AppGatewayHttps.DEFAULTS)))
                .thenReturn(true);
        service().apply(req, "admin");
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                completed -> "SUCCESS".equals(completed.getStatus())));
        verify(client).applyIstioHttps("c1", AppGatewayHttps.DEFAULTS, CRT_PEM, KEY_PEM);
    }

    @Test
    void istioUploadsAfterHelmThenUpdatesGatewayAndAllExistingHttpsNamespaces() {
        previousIstioHttps();
        var settings = AppGatewayHttps.DEFAULTS;
        var req = istioRequest(new IstioHttpsInstallRequest(" ACKCP.CLOUD ", "ackcp-cloud-tls", CRT_PEM, KEY_PEM));
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(settings))).thenReturn(true);
        when(ingressPorts.httpsNamespaces("c1")).thenReturn(List.of("orders", "accounts"));

        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        var order = org.mockito.Mockito.inOrder(client, ingressListeners);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        order.verify(client).applyComponent(eq("c1"), eq("istio"), eq("EDIT"), specs.capture());
        order.verify(client).applyIstioHttps("c1", settings, CRT_PEM, KEY_PEM);
        order.verify(client).ensureExternalGateway(eq("c1"), eq("istio-system"), eq("external-gateway"),
                eq("external-gateway"), any(), any(), eq(settings));
        order.verify(ingressListeners).sync("c1", "orders");
        order.verify(ingressListeners).sync("c1", "accounts");

        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        var saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        String snapshot = saved.getValue().getValuesSnapshot();
        var current = json.readTree(snapshot).path("__platform").path("istioHttps");
        assertThat(current.size()).isEqualTo(2);
        assertThat(current.path("hostname").asString()).isEqualTo("ackcp.cloud");
        assertThat(current.path("secretName").asString()).isEqualTo("ackcp-cloud-tls");
        assertThat(json.writeValueAsString(specs.getValue())).doesNotContain("istioHttps", "ackcp-cloud-tls", "BEGIN");
        assertThat(snapshot).doesNotContain("BEGIN", "tlsKey", "tlsCert");
        assertThat(req.toString()).doesNotContain("BEGIN", "MIIB", "MIIE");
        assertThat(req.getIstioHttps().toString()).doesNotContain("MIIB", "MIIE");
        assertThat(json.writeValueAsString(req)).doesNotContain("MIIB", "MIIE");
    }

    @Test
    void istioOmittedInputInheritsOnlyNonSensitiveSettingsWithoutUploadingOrResyncing() {
        previousIstioHttps();
        var req = istioRequest(null);
        var saved = new AppGatewayHttps.Settings("previous.example.com", "previous-tls");
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(saved))).thenReturn(true);

        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        verify(mapper).insert(org.mockito.ArgumentMatchers.argThat(op ->
                op.getValuesSnapshot().contains("previous-tls") && op.getValuesSnapshot().contains("previous.example.com")));
        verify(client, never()).applyIstioHttps(any(), any(), any(), any());
        verify(ingressPorts, never()).httpsNamespaces(any());
    }

    @Test
    void istioExplicitExistingSecretIsCheckedWithoutUploadingPem() {
        previousIstioHttps();
        var req = istioRequest(new IstioHttpsInstallRequest(null, "previous-tls", " ", null));
        var settings = new AppGatewayHttps.Settings("previous.example.com", "previous-tls");
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(settings))).thenReturn(true);

        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        verify(client).applyIstioHttps("c1", settings, null, null);
        verify(ingressPorts, never()).httpsNamespaces(any());
    }

    @Test
    void istioRejectsIncompleteOrUnsafeHttpsInputBeforeWritingAnOperation() {
        for (var input : List.of(
                new IstioHttpsInstallRequest(null, null, CRT_PEM, null),
                new IstioHttpsInstallRequest(null, null, "", KEY_PEM),
                new IstioHttpsInstallRequest(null, "other", CRT_PEM, KEY_PEM),
                new IstioHttpsInstallRequest("https://bad.host", null, null, null),
                new IstioHttpsInstallRequest(null, "other-ns/tls", null, null))) {
            var req = istioRequest(input);
            assertThatThrownBy(() -> service().apply(req, "admin"))
                    .isInstanceOf(com.coding.common.exception.CloudPlatformException.class)
                    .hasMessageNotContaining("BEGIN");
        }
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    @Test
    void istioFailureDoesNotPersistSensitiveErrorsOrApplyGateway() {
        var req = istioRequest(new IstioHttpsInstallRequest(null, null, CRT_PEM, KEY_PEM));
        doThrow(new IllegalStateException(KEY_PEM)).when(client).applyIstioHttps(any(), any(), any(), any());
        service().apply(req, "admin");
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("证书")
                        && !op.getMessage().contains("MIIE") && op.getLogTail() == null));
        verify(client, never()).ensureExternalGateway(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void istioGatewayFailureWithInheritedSettingsFailsOperation() {
        previousIstioHttps();
        var req = istioRequest(null);
        service().apply(req, "admin");
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("external-gateway")));
        verify(ingressPorts, never()).httpsNamespaces(any());
    }

    @Test
    void istioRecordsFailedSyncAfterTryingEveryHttpsNamespace() {
        previousIstioHttps();
        var req = istioRequest(new IstioHttpsInstallRequest("new.example.org", "new-tls", null, null));
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), any())).thenReturn(true);
        when(ingressPorts.httpsNamespaces("c1")).thenReturn(List.of("first", "second"));
        doThrow(new IllegalArgumentException(KEY_PEM)).when(ingressListeners).sync("c1", "first");
        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("ListenerSet")
                        && !op.getMessage().contains("MIIE")));
        verify(ingressListeners).sync("c1", "second");
    }

    @Test
    void istioPemIsAcceptedFromJsonButNeverSerializedBack() {
        var json = tools.jackson.databind.json.JsonMapper.builder().build();
        var request = json.readValue("""
                {"componentCode":"istio","istioHttps":{"hostname":"ackcp.cloud","secretName":"ackcp-cloud-tls",
                "tlsCert":"example-cert","tlsKey":"example-private-key"}}
                """, ComponentApplyRequest.class);
        assertThat(request.getIstioHttps().getTlsKey()).isEqualTo("example-private-key");
        assertThat(request.getIstioHttps().getTlsCert()).isEqualTo("example-cert");
        assertThat(json.writeValueAsString(request)).doesNotContain("example-private-key", "example-cert");
        assertThat(request.toString()).doesNotContain("example-private-key", "example-cert");
    }

    @Test
    void istioHboneWindowsThatCanStallConnectionsAreRejectedBeforeHelm() {
        // 2026-11-12：100 × 4MiB > 16MiB（Istio 默认）就是 movie 看视频卡死全站的配置，不能下发
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);

        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest("c1", "istio", "EDIT", null,
                Map.of(com.coding.platformapi.components.HboneWindows.ZTUNNEL_STREAMS_KEY, "100",
                        com.coding.platformapi.components.HboneWindows.ZTUNNEL_CONNECTION_KEY,
                        String.valueOf(16 * 1024 * 1024))), "admin"))
                .hasMessageContaining("必须小于整条连接的缓冲上限");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void istioHboneWindowsReachHelmAsStringsEvenWhenSentAsNumbers() {
        // chart 把 env 写成 value: "{{ $val }}"：数字到 Helm 是 float64，268435456 会变成 2.68435456e+08
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);

        service().apply(new ComponentApplyRequest("c1", "istio", "EDIT", null,
                Map.of(com.coding.platformapi.components.HboneWindows.ISTIOD_CONNECTION_KEY, 512L * 1024 * 1024,
                        com.coding.platformapi.components.HboneWindows.ZTUNNEL_STREAMS_KEY, 8)), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("istio"), eq("EDIT"), specs.capture());
        ReleaseInstallSpecDTO istiod = specs.getValue().stream()
                .filter(r -> "istiod".equals(r.getReleaseName())).findFirst().orElseThrow();
        ReleaseInstallSpecDTO ztunnel = specs.getValue().stream()
                .filter(r -> "ztunnel".equals(r.getReleaseName())).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> pilotEnv = (Map<String, Object>)
                ((Map<String, Object>) istiod.getValues().get("pilot")).get("env");
        assertThat(pilotEnv)
                .containsEntry("PILOT_HBONE_INITIAL_CONNECTION_WINDOW_SIZE", "536870912")
                .containsEntry("PILOT_HBONE_INITIAL_STREAM_WINDOW_SIZE", "1048576")
                .containsEntry("PILOT_ENABLE_AMBIENT", "true");
        @SuppressWarnings("unchecked")
        Map<String, Object> ztunnelEnv = (Map<String, Object>) ztunnel.getValues().get("env");
        assertThat(ztunnelEnv)
                .containsEntry("POOL_MAX_STREAMS_PER_CONNECTION", "8")
                .containsEntry("HTTP2_STREAM_WINDOW_SIZE", "4194304")
                .containsEntry("HTTP2_CONNECTION_WINDOW_SIZE", "134217728");
    }

    @Test
    void replayingAnOlderSnapshotFillsTheMissingPortListeners() {
        // 功能上线前装的 istio：快照里的端口行没有 listener。重放要按默认行补齐，
        // 否则 external-gateway CR 不会生成（用户会看到"重放了但没变化"）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setComponentCode("istio");
        last.setStatus("SUCCESS");
        last.setToVersion("1.30.6");
        last.setValuesSnapshot("{\"external-gateway\":{\"name\":\"external-gateway\",\"service\":{"
                + "\"type\":\"NodePort\",\"ports\":["
                + "{\"name\":\"status-port\",\"port\":15021,\"targetPort\":15021,\"protocol\":\"TCP\"},"
                + "{\"name\":\"http2\",\"port\":80,\"targetPort\":80,\"protocol\":\"TCP\",\"nodePort\":80},"
                + "{\"name\":\"https\",\"port\":443,\"targetPort\":443,\"protocol\":\"TCP\",\"nodePort\":443}]}}}");
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(last);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);

        service().apply(new ComponentApplyRequest("c1", "istio", "UPGRADE", null, Map.of()), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GatewayListenerDTO>> listeners = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).ensureExternalGateway(eq("c1"), eq("istio-system"),
                eq("external-gateway"), eq("external-gateway"), listeners.capture(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any());
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getPort)
                .containsExactly(80, 443);
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getProtocol)
                .containsExactly("HTTP", "TLS");
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getTlsMode)
                .containsExactly(null, "Passthrough");
    }

    @Test
    void anExplicitServiceOnlyPortIsNotReintroducedByTheListenerDefaults() {
        // 用户把 443 改成「仅 Service」：提交的端口行里 listener=""。
        // 不能被"存量快照补齐"逻辑当成缺失再补回 TLS（2026-10-20 实报：选了仅 Service 仍出现在 Gateway CR）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);
        Map<String, Object> editable = Map.of("service.ports", List.of(
                Map.of("name", "status-port", "port", 15021, "targetPort", 15021,
                        "protocol", "TCP", "listener", ""),
                Map.of("name", "http2", "port", 80, "targetPort", 80,
                        "protocol", "TCP", "listener", "HTTP"),
                Map.of("name", "https", "port", 443, "targetPort", 443,
                        "protocol", "TCP", "listener", "")));

        service().apply(new ComponentApplyRequest("c1", "istio", "INSTALL", null, editable), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GatewayListenerDTO>> listeners = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).ensureExternalGateway(eq("c1"), eq("istio-system"),
                eq("external-gateway"), eq("external-gateway"), listeners.capture(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any());
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getPort)
                .containsExactly(80);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shrinkingOrDisablingPoolWithActivePortsRejected(boolean disable) {
        // 缩小端口池时，新范围之外还有应用在用的端口 → 拒绝并逐条列出（否则那些应用会静默断流）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(new PlatformComponentOperation());
        com.coding.data.models.system.PlatformIngressPort used = new com.coding.data.models.system.PlatformIngressPort();
        used.setAppId("shop");
        used.setServiceKey("api");
        used.setPort(20500);
        var range = disable ? null : new IngressPortService.PortRange(20000, 20099);
        when(ingressPorts.activeOutside("c1", range))
                .thenReturn(List.of(used));

        var pool = new java.util.HashMap<String, Integer>();
        pool.put("from", disable ? null : 20000);
        pool.put("to", disable ? null : 20099);
        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest("c1", "istio", "UPGRADE", null,
                Map.of("platform.ingressPortPool", pool)), "admin"))
                .hasMessageContaining("shop").hasMessageContaining("20500")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
        verify(appClient, never()).usedNodePorts(anyString());
        verify(mapper, never()).insert(any());
    }

    private static NodePortUseDTO occupied(String namespace, String name, int port) {
        var use = new NodePortUseDTO();
        use.setNamespace(namespace);
        use.setName(name);
        use.setNodePort(port);
        return use;
    }

    @ParameterizedTest
    @CsvSource({"other,external-gateway", "istio-system,other"})
    void expandingGatewayPoolRejectsAnotherServiceBeforeStartingHelm(String namespace, String name) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        var last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"external-gateway":{"platform":{"ingressPortPool":{"from":32180,"to":32180}}}}
                """);
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(last);
        when(appClient.usedNodePorts("c1")).thenReturn(List.of(
                occupied("istio-system", "external-gateway", 32180), occupied(namespace, name, 32181)));
        var req = new ComponentApplyRequest("c1", "istio", "UPGRADE", null,
                Map.of("platform.ingressPortPool", Map.of("from", 32180, "to", 32181)));

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("32181").hasMessageNotContaining("other")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
        verify(appClient).usedNodePorts("c1");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void gatewayInstallRespectsUnpublishedNodePortReservations(boolean app) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        if (app) {
            var draft = new PlatformAppService();
            draft.setDesiredJson("""
                    {"expose":"nodeport","nodePort":32180}
                    """);
            when(appServices.selectNodePortServicesInCluster("c1")).thenReturn(List.of(draft));
        } else {
            var endpoint = new PlatformMiddlewareExpose();
            endpoint.setNodePort(32180);
            when(middleware.selectNodePortsInCluster("c1")).thenReturn(List.of(endpoint));
        }
        var req = new ComponentApplyRequest("c1", "istio", "INSTALL", null,
                Map.of("platform.ingressPortPool", Map.of("from", 32180, "to", 32181)));

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("32180")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
        verify(mapper, never()).insert(any());
    }

    @Test
    void gatewayRechecksExplicitNodePortsOutsideThePoolAfterRelease() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(appClient.usedNodePorts("c1")).thenReturn(List.of(occupied("other", "svc", 30443)))
                .thenReturn(List.of());
        var req = new ComponentApplyRequest("c1", "istio", "INSTALL", null, Map.of(
                "service.ports", List.of(Map.of("name", "https", "port", 443, "nodePort", 30443))));

        var service = service();
        assertThatThrownBy(() -> service.apply(req, "admin"))
                .hasMessageContaining("30443")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
        verify(mapper, never()).insert(any());

        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);
        assertThat(service.apply(req, "admin")).isEqualTo(1L);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("istio"), eq("INSTALL"), any());
    }

    @Test
    void gatewayCannotStartWhenTheClusterPortListIsUnavailable() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(new PlatformComponentOperation());
        when(appClient.usedNodePorts("c1")).thenThrow(new IllegalStateException("unavailable"));
        var req = new ComponentApplyRequest("c1", "istio", "UPGRADE", null, Map.of());

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("读取集群已占用的 NodePort 失败")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isNotEqualTo(10054));
        verify(mapper, never()).insert(any());
    }

    @Test
    void poolOverlappingThePortTableRejected() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);

        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest("c1", "istio", "INSTALL", null,
                Map.of("platform.ingressPortPool", Map.of("from", 1, "to", 100))), "admin"))
                .hasMessageContaining("80")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
        verify(mapper, never()).insert(any());
    }

    @Test
    void gatewayGetsAllowedListenersWhenPoolEnabled() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(appClient.usedNodePorts("c1")).thenReturn(List.of(
                occupied("istio-system", "external-gateway", 20000), occupied("other", "svc", 443)));
        when(appClient.usedNodePorts("c2")).thenReturn(List.of(occupied("other", "svc", 20000)));
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(new PlatformComponentOperation());
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any())).thenReturn(true);

        service().apply(new ComponentApplyRequest("c1", "istio", "UPGRADE", null, Map.of()), "admin");

        verify(appClient).usedNodePorts("c1");
        verify(appClient, never()).usedNodePorts("c2");
        verify(client, timeout(5000)).ensureExternalGateway(eq("c1"), eq("istio-system"),
                eq("external-gateway"), eq("external-gateway"), any(),
                eq(Map.of("ingress.platform.coding/ports", "true")));
    }

    @Test
    void gatewayGetsNoAllowedListenersWhenPoolDisabled() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>any())).thenReturn(true);
        java.util.Map<String, Object> cleared = new java.util.HashMap<>();
        cleared.put("from", null);
        cleared.put("to", null);

        service().apply(new ComponentApplyRequest("c1", "istio", "INSTALL", null,
                Map.of("platform.ingressPortPool", cleared)), "admin");

        verify(appClient, never()).usedNodePorts(anyString());
        verify(client, timeout(5000)).ensureExternalGateway(eq("c1"), eq("istio-system"),
                eq("external-gateway"), eq("external-gateway"), any(),
                org.mockito.ArgumentMatchers.<Map<String, String>>isNull());
    }

    @Test
    void applyRejectsASecondRunningOperationForTheSameComponent() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(1);
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of());

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("正在执行");
        verify(mapper, never()).insert(any());
    }

    @Test
    void aSuccessfulRunMarksSuccessAndRefreshesTheProbe() throws Exception {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        CountDownLatch done = new CountDownLatch(1);
        doAnswer(inv -> {
            done.countDown();
            return null;
        }).when(components).refresh("c1");

        Long id = service().apply(new ComponentApplyRequest(
                "c1", "metrics-server", "INSTALL", null, Map.of()), "admin");

        assertThat(id).isEqualTo(1L);
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        // ⭐ 装完必须刷新探测，否则页面还显示"未安装"
        verify(components).refresh("c1");
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
    }

    @Test
    void aSuccessfulUpgradePreservesTheOfflineNodeNotice() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countAttempted("c1", "metrics-server")).thenReturn(1);
        var result = successResult();
        result.setMessage("节点 gpu-node1 离线，恢复后请检查组件状态。");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(result);

        service().apply(new ComponentApplyRequest(
                "c1", "metrics-server", "UPGRADE", null, Map.of()), "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus()) && result.getMessage().equals(op.getMessage())));
    }

    @Test
    void revocationAfterQueueingCancelsBeforeApplyingAnything() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        org.mockito.Mockito.doThrow(new com.coding.common.components.jwt.ComponentAuthorization.Denied("当前账号已无权管理集群组件"))
                .when(authorization).checkBearer(any(), org.mockito.ArgumentMatchers.eq(false));
        service().apply(new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()), "admin");
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "CANCELED".equals(op.getStatus()) && op.getMessage().contains("已无权")
                        && op.getLogTail().contains("platform-metrics-server：未执行")));
        verify(client, org.mockito.Mockito.never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void partialRevocationShowsWhatRanAndWhatWasSkipped() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        var result = successResult();
        var skipped = new com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO();
        skipped.setReleaseName("next");
        skipped.setStatus("SKIPPED");
        skipped.setMessage("当前账号已无权管理集群组件");
        result.setSuccess(false);
        result.setMessage("next 未执行（当前账号已无权管理集群组件）");
        result.setReleases(List.of(result.getReleases().getFirst(), skipped));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(result);
        service().apply(new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()), "admin");
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "CANCELED".equals(op.getStatus()) && op.getMessage().contains("next 未执行")
                        && op.getLogTail().contains("platform-metrics-server：成功\nnext：未执行 — 当前账号已无权")));
    }

    @Test
    void aFailedRunRecordsTheHelmMessage() throws Exception {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(failureResult());

        service().apply(new ComponentApplyRequest(
                "c1", "metrics-server", "INSTALL", null, Map.of()), "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("预检")
                        && op.getLogTail().contains("platform-metrics-server：失败")));
    }

    @Test
    void upgradeRequiresAPriorPlatformInstall() {
        // spec 决策 10：手工装的 release 平台不接管
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        when(mapper.selectLatestSuccess("c1", "metrics-server")).thenReturn(null);

        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest(
                "c1", "metrics-server", "UPGRADE", null, Map.of()), "admin"))
                .hasMessageContaining("不接管");
        verify(mapper, never()).insert(any());
    }

    @Test
    void anUpgradeAfterAFailedPlatformInstallIsStillAllowed() {
        // 平台自己装过但没成功（例如 Tempo 起不来、helm 超时）：release 是平台建的，
        // 不能因为一次失败就把组件永久锁成"外部安装"，否则用户连改配置重试都做不到
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        when(mapper.selectLatestSuccess("c1", "metrics-server")).thenReturn(null);
        when(mapper.countAttempted("c1", "metrics-server")).thenReturn(1);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        service().apply(new ComponentApplyRequest("c1", "metrics-server", "UPGRADE", null, null), "admin");

        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void valuesFromTheLastSuccessAreReusedOnUpgrade() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setId(1L);
        last.setToVersion("1.0.0");
        last.setValuesSnapshot(
                "{\"platform-metrics-server\":{\"args\":[\"--kubelet-insecure-tls\"],\"replicas\":3}}");
        when(mapper.selectLatestSuccess("c1", "metrics-server")).thenReturn(last);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        service().apply(new ComponentApplyRequest("c1", "metrics-server", "UPGRADE", null, null), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("metrics-server"),
                org.mockito.ArgumentMatchers.eq("UPGRADE"), captor.capture());
        assertThat(captor.getValue().get(0).getValues()).containsEntry("replicas", 3);
    }

    @Test
    void aVeryLongHelmMessageIsTruncatedBeforePersisting() {
        // message 是 VARCHAR(1024)：超长会让 UPDATE 失败，真正的失败原因反而丢失
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        ComponentInstallResultDTO failure = failureResult();
        failure.setMessage("x".repeat(5000));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(failure);

        service().apply(new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()), "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().length() == 1000));
    }

    @Test
    void aConcurrentInsertIsRejectedWithAFriendlyMessage() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        org.mockito.Mockito.doThrow(new DuplicateKeyException("dup")).when(mapper).insert(any());

        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest(
                "c1", "metrics-server", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("正在执行");
    }

    @Test
    void theWorkerCarriesTheRequestersAuthorization() {
        // 真实故障：worker 在虚拟线程里跑，没有请求上下文 → k8s-server 401 → 操作 FAILED
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        java.util.concurrent.atomic.AtomicReference<String> seen = new java.util.concurrent.atomic.AtomicReference<>();
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
            seen.set(com.coding.platformapi.k8s.K8sServerGateway.delegatedAuthorization());
            return successResult();
        });

        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader(org.springframework.http.HttpHeaders.AUTHORIZATION, "Bearer from-user");
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            service().apply(new ComponentApplyRequest(
                    "c1", "metrics-server", "INSTALL", null, Map.of()), "admin");

            verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                    op -> "SUCCESS".equals(op.getStatus())));
            assertThat(seen.get()).isEqualTo("Bearer from-user");
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void nestedContractValuesAreDeepMergedAndPlaceholdersResolved() {
        // 批② 的契约是嵌套的（prometheus.prometheusSpec.*），浅合并会把整棵子树替换掉；
        // 占位符 ${cluster.name} 必须换成真实集群名
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("prometheus", Map.of("prometheusSpec", Map.of(
                                        "externalLabels", Map.of("cluster_name", "${cluster.name}"),
                                        "ruleSelectorNilUsesHelmValues", false))),
                                Map.of("prometheus.prometheusSpec.retention", "10d"))), List.of()));

        service(catalog).apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL",
                null, Map.of("prometheus.prometheusSpec.retention", "30d")), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"), org.mockito.ArgumentMatchers.eq("prometheus-operator"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) ((Map<String, Object>)
                captor.getValue().get(0).getValues().get("prometheus")).get("prometheusSpec");
        assertThat(spec).containsEntry("retention", "30d")            // ⚙️ 用户值覆盖默认
                .containsEntry("ruleSelectorNilUsesHelmValues", false); // 🔒 契约值仍在
        @SuppressWarnings("unchecked")
        Map<String, Object> labels = (Map<String, Object>) spec.get("externalLabels");
        assertThat(labels).containsEntry("cluster_name", "coding-cluster");
    }

    @Test
    void serverSideApplyModeSurvivesMergeAndValueResolution() {
        // 超大 chart（Calico CRD）不能当 Helm release 装：mergeValues / resolveValues 重建
        // ReleaseSpec 时必须带上 applyMode，否则会退回 Helm 并在 Secret 1MiB 上限处失败
        // （与 primary/appVersion 丢标记同一类 bug）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "calico")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-calico-crds", "tigera-operator", "projectcalico-crds", "v3.33.0",
                                Map.of(), Map.of())
                                .withApplyMode(com.coding.platformapi.components.ReleaseSpec.APPLY_SERVER_SIDE)),
                        List.of()));

        service(catalog).apply(new ComponentApplyRequest("c1", "calico", "INSTALL", null, Map.of()), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"), org.mockito.ArgumentMatchers.eq("calico"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        assertThat(captor.getValue().get(0).getApplyMode())
                .isEqualTo(com.coding.platformapi.components.ReleaseSpec.APPLY_SERVER_SIDE);
    }

    @Test
    void thanosRetentionBelowThanosMinimumsIsRejectedBeforeHelm() {
        // 2026-10-20 实锤：三档保留期都填 1d 时 helm 装成功，但 compactor 启动即崩
        // （raw resolution must be higher than ... (40 hours)）。必须在下发 helm 之前拒掉
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(),
                                Map.of("compactor.retention.resolutionRaw", "30d",
                                        "compactor.retention.resolution5m", "90d",
                                        "compactor.retention.resolution1h", "365d"))), List.of()));
        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null,
                Map.of("compactor.retention.resolutionRaw", "1d",
                        "compactor.retention.resolution5m", "1d",
                        "compactor.retention.resolution1h", "1d")), "admin"))
                .hasMessageContaining("40h");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void thanosRetentionFromThePreviousSnapshotIsAlsoValidated() {
        // 升级时表单没带保留期 → 沿用上次快照；快照里的坏值同样不能放行（否则"修好"永远修不好）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("{\"platform-thanos\":{\"compactor\":{\"retention\":"
                + "{\"resolutionRaw\":\"1d\",\"resolution5m\":\"1d\",\"resolution1h\":\"1d\"}}}}");
        when(mapper.selectLatestSuccess("c1", "prometheus-operator")).thenReturn(last);
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(),
                                Map.of("compactor.retention.resolutionRaw", "30d",
                                        "compactor.retention.resolution5m", "90d",
                                        "compactor.retention.resolution1h", "365d"))), List.of()));
        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "UPGRADE", null, Map.of()), "admin"))
                .hasMessageContaining("40h");
        verify(mapper, never()).insert(any());
    }

    @Test
    void anEmptyThanosReceiveUrlFailsBeforeCreatingAnOperation() {
        // 空 remoteWrite url 装出来的 Prometheus 永远上报不了，且运行时没有任何报错
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))),
                                Map.of())), List.of()));

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("thanos.receive.url");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void platformAlertingIsPushedAfterASuccessfulInstall() {
        // 告警联动：安装成功后下发 Secret + AlertmanagerConfig；token 必须剥掉 Bearer 前缀
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of(), Map.of())), List.of(), true));

        ComponentInstallService svc = service(catalog);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "alertWebhookToken", "Bearer sd");

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "http://gateway:8090/api/alert/webhook"), "admin");

        verify(client, timeout(5000)).applyPlatformAlerting(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("monitor"),
                org.mockito.ArgumentMatchers.eq("http://gateway:8090/api/alert/webhook?clusterId=c1"),
                org.mockito.ArgumentMatchers.eq("sd"));
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
    }

    @Test
    void aFailedPlatformAlertingMarksTheOperationFailedWithAClearMessage() {
        // helm 成功但告警联动失败：不能报 SUCCESS 后静默丢掉 —— 告警收不到，页面却显示装好了
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        doThrow(new RuntimeException("subjectaccessreviews forbidden"))
                .when(client).applyPlatformAlerting(anyString(), anyString(), anyString(), anyString());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of(), Map.of())), List.of(), true));

        ComponentInstallService svc = service(catalog);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "alertWebhookToken", "Bearer sd");

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "http://gateway:8090/api/alert/webhook"), "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("告警联动")));
    }

    @Test
    void theFormSuppliedWebhookUrlIsAppendedWithTheClusterId() {
        // 用户在建表里填的地址优先；clusterId 仍由后端拼
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of(), Map.of())), List.of(), true));

        ComponentInstallService svc = service(catalog);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "alertWebhookToken", "Bearer sd");

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "https://gateway.example/api/alert/webhook"), "admin");

        verify(client, timeout(5000)).applyPlatformAlerting(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("monitor"),
                org.mockito.ArgumentMatchers.eq("https://gateway.example/api/alert/webhook?clusterId=c1"),
                org.mockito.ArgumentMatchers.eq("sd"));
    }

    @Test
    void aMissingWebhookUrlIsRejectedBeforeInstalling() {
        // 没有地址就别开始装 —— 装完再失败会让用户以为告警已生效
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of(), Map.of())), List.of(), true));

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("告警回调地址");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void theFormSuppliedThanosUrlIsUsed() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))),
                                Map.of())), List.of(), false, true));

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                null, "http://thanos:9999/receive"), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        Object remoteWrite = captor.getValue().get(0).getValues().get("remoteWrite");
        assertThat(remoteWrite.toString()).contains("http://thanos:9999/receive").doesNotContain("default:19291");
    }

    @Test
    void aMissingThanosUrlIsRejectedBeforeInstalling() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of(), Map.of())), List.of(), false, true));

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("Thanos Receive");
        verify(mapper, never()).insert(any());
    }

    @Test
    void thePreviouslyUsedAddressesAreReusedWhenTheFormDoesNotSendThem() {
        // 表单只在"改过"时才发地址；没发就沿用上次成功操作里记的（__platform），别被平台默认值覆盖
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setId(1L);
        last.setToVersion("92.10.1");
        last.setValuesSnapshot("{\"platform-kps\":{}, \"__platform\":{"
                + "\"alertWebhookUrl\":\"http://prev:8090/api/alert/webhook\","
                + "\"thanosReceiveUrl\":\"http://prev-thanos:19291/receive\"}}");
        when(mapper.selectLatestSuccess("c1", "prometheus-operator")).thenReturn(last);
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))),
                                Map.of())), List.of(), true, true));

        ComponentInstallService svc = service(catalog);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "alertWebhookToken", "sd");

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "UPGRADE", null, Map.of()), "admin");

        verify(client, timeout(5000)).applyPlatformAlerting(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("monitor"),
                org.mockito.ArgumentMatchers.eq("http://prev:8090/api/alert/webhook?clusterId=c1"),
                org.mockito.ArgumentMatchers.eq("sd"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue().get(0).getValues().toString()).contains("http://prev-thanos:19291/receive");
    }

    @Test
    void editableDefaultsApplyOnFirstInstallAndBlankStorageClassIsOmitted() {
        // 表单没改的字段 = recipe 默认值（第一次安装没有"上次快照"可继承）。
        // 空的 StorageClass 表示"跟随集群默认存储类"，不能以 storageClassName: "" 落进 values ——
        // K8s 里空串是"不用动态供给"，会装出一个永远 Pending 的 PVC。
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("prometheus", Map.of("prometheusSpec", Map.of(
                                        "externalLabels", Map.of("cluster_name", "${cluster.name}")))),
                                Map.of(
                                        "prometheus.prometheusSpec.retention", "15d",
                                        "prometheus.prometheusSpec.storageSpec"
                                                + ".volumeClaimTemplate.spec.storageClassName", "",
                                        "prometheus.prometheusSpec.storageSpec"
                                                + ".volumeClaimTemplate.spec.resources.requests.storage", "50Gi"))),
                        List.of()));

        service(catalog).apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL",
                null, null), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"), org.mockito.ArgumentMatchers.eq("prometheus-operator"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) ((Map<String, Object>)
                captor.getValue().get(0).getValues().get("prometheus")).get("prometheusSpec");

        assertThat(spec).containsEntry("retention", "15d");
        @SuppressWarnings("unchecked")
        Map<String, Object> claimSpec = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                spec.get("storageSpec")).get("volumeClaimTemplate")).get("spec");
        @SuppressWarnings("unchecked")
        Map<String, Object> requests = (Map<String, Object>) ((Map<String, Object>)
                claimSpec.get("resources")).get("requests");
        assertThat(requests).containsEntry("storage", "50Gi");
        assertThat(claimSpec).doesNotContainKey("storageClassName");
    }

    @Test
    void aCredentialSecretOutsideTheThanosNamespaceIsRejected() {
        // 凭证只允许在 Thanos 自己的命名空间（monitor）里找
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("MANAGEMENT", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(), Map.of())),
                        List.of(), false, false, true));

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest("c1", "prometheus-operator",
                "INSTALL", null, null, null, null, new com.coding.platformapi.models.ThanosInstallRequest(
                        "default", "minio-creds", "minio.default.svc:9000", "thanos", false)), "admin"))
                .hasMessageContaining("monitor");
        verify(mapper, never()).insert(any());
    }

    @Test
    void aBundledReleaseVersionIsNotAValidTargetVersion() {
        // 0.47.2 是随附的 platform-thanos 的版本，不是 prometheus-operator 的版本。
        // 允许它当 targetVersion 会把操作记录写成"已升级到 0.47.2"，下次页面就按这个版本比
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("MANAGEMENT", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1", Map.of(), Map.of()),
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(), Map.of())),
                        List.of()));

        assertThatThrownBy(() -> service(catalog).apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", "0.47.2", null), "admin"))
                .hasMessageContaining("未知的目标版本");
        verify(mapper, never()).insert(any());
    }

    @Test
    void managementPrometheusDefaultsRemoteWriteToTheInClusterReceiver() {
        // 表单不填时用 recipe 的预填值（集群内 receive，10908）。
        // 平台配置 thanos.receive.url 是业务集群的跨集群入口，不能拿来当管理集群的默认值
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("MANAGEMENT", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("prometheus", Map.of("prometheusSpec", Map.of(
                                        "remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))))),
                                Map.of()),
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(), Map.of())),
                        List.of(), false, true, true, false,
                        "http://platform-thanos-receive.monitor.svc:10908/api/v1/receive"));

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, null, null, null,
                new com.coding.platformapi.models.ThanosInstallRequest(
                        "monitor", "minio-creds", "minio.default.svc:9000", "thanos", false)), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"), org.mockito.ArgumentMatchers.eq("prometheus-operator"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        assertThat(captor.getValue().get(0).getValues().toString())
                .contains("platform-thanos-receive.monitor.svc:10908")
                .doesNotContain("9999");
    }

    @Test
    void tektonProfileFromTheFormLandsInTektonConfig() {
        // profile 是安装表单参数：占位符 ${tekton.profile} 必须替换成用户选的值
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "tekton")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("tekton", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                                Map.of(
                                        "operator", Map.of("autoInstallComponents", false),
                                        "extraObjects", List.of(Map.of(
                                                "kind", "TektonConfig",
                                                "spec", Map.of("profile", "${tekton.profile}")))),
                                Map.of())),
                        List.of(), false, false, false, false, null, true));

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "tekton", "INSTALL", null, null);
        req.setTektonProfile("basic");
        service(catalog).apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"), org.mockito.ArgumentMatchers.eq("tekton"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> extra = (List<Map<String, Object>>)
                captor.getValue().get(0).getValues().get("extraObjects");
        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) extra.get(0).get("spec");
        assertThat(spec).containsEntry("profile", "basic");
    }

    @Test
    void anUnknownTektonProfileIsRejectedBeforeInstalling() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("tekton", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                                Map.of(), Map.of())),
                        List.of(), false, false, false, false, null, true));

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "tekton", "INSTALL", null, null);
        req.setTektonProfile("full");
        assertThatThrownBy(() -> service(catalog).apply(req, "admin"))
                .hasMessageContaining("不支持的 Tekton profile");
        verify(mapper, never()).insert(any());
    }

    @Test
    void thanosObjstoreIsWrittenBeforeHelm() {
        // Pod 会挂载 objstore Secret：必须先生成它，再跑 helm
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("MANAGEMENT", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1", Map.of(), Map.of())),
                        List.of(), true, false, true));

        ComponentInstallService svc = service(catalog);
        org.springframework.test.util.ReflectionTestUtils.setField(svc, "alertWebhookToken", "sd");

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "http://gateway:8090/api/alert/webhook", null,
                new com.coding.platformapi.models.ThanosInstallRequest(
                        "monitor", "minio-creds", "minio.default.svc:9000", "thanos", true)), "admin");

        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(client);
        inOrder.verify(client).applyThanosObjstore("c1", "monitor", "minio-creds",
                "minio.default.svc:9000", "thanos", true, "monitor", "platform-thanos-objstore");
        inOrder.verify(client).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void aMissingThanosParameterIsRejectedBeforeInstalling() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("MANAGEMENT", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1", Map.of(), Map.of())),
                        List.of(), true, false, true));

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "http://gateway:8090/api/alert/webhook"), "admin"))
                .hasMessageContaining("凭证 Secret");
        verify(mapper, never()).insert(any());
    }

    @Test
    void anUnknownCalicoEncapsulationIsRejectedBeforeHelm() {
        // 表单是下拉，但后端也必须拒：Calico 收到未知封装方式不是"报错退出"，
        // 而是装完跨节点 Pod 不通（排查成本极高）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "calico")).thenReturn(0);

        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest(
                "c1", "calico", "INSTALL", null, Map.of(), null, null, null,
                new com.coding.platformapi.models.CalicoInstallRequest("172.16.0.0/16", "GRE")), "admin"))
                .hasMessageContaining("封装方式");
        verify(mapper, never()).insert(any());
    }

    @Test
    void theFormSuppliedCalicoParametersAreUsed() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "calico")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                                Map.of("installation", Map.of("calicoNetwork", Map.of(
                                        "ipPools", List.of(Map.of(
                                                "cidr", "${calico.podCidr}",
                                                "encapsulation", "${calico.encapsulation}"))))),
                                Map.of())), List.of(), false, false, false, true));

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "calico", "INSTALL", null, Map.of(), null, null, null,
                new com.coding.platformapi.models.CalicoInstallRequest("172.16.0.0/16", "IPIP")), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue().get(0).getValues().toString())
                .contains("172.16.0.0/16").contains("IPIP")
                .doesNotContain("10.0.0.0/16");
    }

    private ComponentApplyRequest calicoRequest(String action, Boolean enabled, String resourceVersion) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        var req = new ComponentApplyRequest("c1", "calico", action, null, Map.of());
        var config = "INSTALL".equals(action)
                ? new CalicoInstallRequest("172.16.0.0/16", "IPIP") : new CalicoInstallRequest();
        config.setHostEndpointAutoCreate(enabled);
        config.setHostEndpointResourceVersion(resourceVersion);
        req.setCalicoInstall(config);
        return req;
    }

    private void existingCalicoInstallation() {
        var op = new PlatformComponentOperation();
        op.setValuesSnapshot("""
                {"__platform":{"calicoInstall":{"podCidr":"172.16.0.0/16","encapsulation":"IPIP",
                    "hostEndpointAutoCreate":true,"hostEndpointResourceVersion":"old"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "calico")).thenReturn(op);
    }

    @ParameterizedTest
    @CsvSource({"INSTALL,,", "INSTALL,false,", "INSTALL,true,", "UPGRADE,,", "UPGRADE,false,31", "UPGRADE,true,31"})
    void onlyExplicitHostEndpointChangesReachTheOperator(String action, Boolean enabled, String resourceVersion) {
        if ("UPGRADE".equals(action)) existingCalicoInstallation();
        if (resourceVersion != null) {
            when(client.calicoHostEndpoint("c1")).thenReturn(
                    new CalicoHostEndpointStatusDTO(!enabled, true, null, resourceVersion));
        }
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        service().apply(calicoRequest(action, enabled, resourceVersion), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("calico"), eq(action), releases.capture());
        var specs = releases.getValue();
        assertThat(specs).extracting(ReleaseInstallSpecDTO::getChartCode)
                .containsExactly("projectcalico-crds", "tigera-operator");
        assertThat(specs.getFirst().getCalicoHostEndpointAutoCreate()).isNull();
        assertThat(specs.getFirst().getCalicoHostEndpointResourceVersion()).isNull();
        var operator = specs.getLast();
        assertThat(operator.getCalicoHostEndpointAutoCreate()).isEqualTo(enabled);
        assertThat(operator.getCalicoHostEndpointResourceVersion()).isEqualTo(resourceVersion);
        assertThat(operator.getValues().toString()).contains("172.16.0.0/16", "IPIP").doesNotContain("hostEndpoint");
        if (resourceVersion == null) verify(client, never()).calicoHostEndpoint(anyString());
    }

    @Test
    void hostEndpointEditRequiresCurrentEditableConfigurationAndAResourceVersion() {
        existingCalicoInstallation();
        var svc = service();
        assertThatThrownBy(() -> svc.apply(calicoRequest("UPGRADE", false, null), "admin"))
                .hasMessageContaining("当前配置版本");
        when(client.calicoHostEndpoint("c1"))
                .thenReturn(new CalicoHostEndpointStatusDTO(true, true, null, "32"))
                .thenReturn(new CalicoHostEndpointStatusDTO(true, false, "外部安装，只读", "31"));
        assertThatThrownBy(() -> svc.apply(calicoRequest("UPGRADE", false, "31"), "admin"))
                .hasMessageContaining("配置已变化");
        assertThatThrownBy(() -> svc.apply(calicoRequest("UPGRADE", false, "31"), "admin"))
                .hasMessageContaining("外部安装");
        verify(mapper, never()).insert(any());
    }

    @Test
    void calicoAlwaysUsesOfficialImagesEvenIfTheFormSaysPlatform() {
        // CNI 自举：calico 固定走官方 —— 即使表单传了「平台 Harbor」，也不把仓库地址交给渲染方。
        // k8s-server 那边 ChartImageOverlay 也会整份跳过；两处判据同一个来源（ImageMirroring）
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "calico")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                                Map.of(), Map.of())), List.of(), false, false, false, true));

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "calico", "INSTALL", null, Map.of(),
                null, null, null,
                new com.coding.platformapi.models.CalicoInstallRequest("172.16.0.0/16", "IPIP"));
        req.setImageSource("PLATFORM");
        service(catalog).apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue()).allSatisfy(s -> assertThat(s.getImageRegistryHost()).isNull());
    }

    @Test
    void aSeaweedfsInstallWithoutStorageClassIsRejectedBeforeHelm() {
        // chart 无条件渲染 storageClassName；空串在 K8s 里是「不用动态供给」，装完是一组永远 Pending 的 PVC，
        // 而 helm 会显示成功 —— 必须在下发前拒
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.49.0",
                                Map.of(), Map.of())), List.of(),
                        false, false, false, false, null, false, null, true));

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "seaweedfs", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("StorageClass");
        verify(mapper, never()).insert(any());
    }

    @Test
    void seaweedRejectsUnavailableStorageBeforeSchedulingTheInstall() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        var catalog = mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(), List.of(),
                        false, false, false, false, null, false, null, true));
        org.mockito.Mockito.doThrow(new IllegalStateException("NFS CSI 未安装"))
                .when(storageClasses).requireProvisioning("c1", java.util.Set.of("custom"), "配置 SeaweedFS 存储");
        var request = new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(), null, null, null,
                null, null, null, new com.coding.platformapi.models.SeaweedInstallRequest(
                        "custom", "2Gi", "50Gi", "20Gi", 1, 2, 1, false, null));
        assertThatThrownBy(() -> service(catalog).apply(request, "admin")).hasMessageContaining("NFS CSI 未安装");
        verify(mapper, never()).insert(any());
    }

    @Test
    void theSeaweedfsFormIsTurnedIntoPvcAndReplicaValues() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "seaweedfs")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.49.0",
                                Map.of("fullnameOverride", "seaweedfs"), Map.of())), List.of(),
                        false, false, false, false, null, false, null, true));

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(), null, null, null,
                null, null, null, new com.coding.platformapi.models.SeaweedInstallRequest(
                        "nfs-client", "2Gi", "50Gi", "20Gi", 1, 2, 1, false, null)), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        String values = captor.getValue().get(0).getValues().toString();
        // 三块 PVC 都是 dynamic provisioning + 同一个 StorageClass；volume 的数据盘是 list
        assertThat(values)
                .contains("persistentVolumeClaim")
                .contains("nfs-client")
                .contains("50Gi")
                .contains("20Gi")
                .contains("2Gi")
                .contains("maxVolumes=0")
                // 副本数来自表单，不被契约值压掉
                .contains("replicas=2")
                .contains("volume={")
                // 默认不装管理台
                .contains("admin={enabled=false}")
                .contains("fullnameOverride=seaweedfs");
    }

    @Test
    void seaweedfsResourceValuesFromTheFormOverrideTheDefaults() {
        // 资源限制挪到 editableValues 才改得动：mergeValues 里契约值最后压（2026-10-30 加表单）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "seaweedfs")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        Map<String, Object> s3Resources = Map.of(
                "requests", Map.of("cpu", "100m", "memory", "256Mi"),
                "limits", Map.of("cpu", "2", "memory", "3Gi"));
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "seaweedfs", "INSTALL", null, Map.of("s3.resources", s3Resources));
        req.setSeaweed(new com.coding.platformapi.models.SeaweedInstallRequest(
                "nfs-client", "2Gi", "50Gi", "20Gi", 1, 1, 1, false, null));

        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        String values = captor.getValue().get(0).getValues().toString();
        assertThat(values)
                .contains("memory=3Gi")          // 表单值压过默认 1Gi
                .contains("-readerCacheSizeMB=256")   // 契约值仍是防 OOM 的护栏
                .contains("memory=1Gi");         // 没动的 filer 仍是默认
    }

    @Test
    void theSeaweedfsFormDoesNotCarryThePlatformDialAddress() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "seaweedfs")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.48.0",
                                Map.of("fullnameOverride", "seaweedfs"), Map.of())), List.of(),
                        false, false, false, false, null, false, null, true));

        service(catalog).apply(new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(),
                null, null, null, null, null, null,
                new com.coding.platformapi.models.SeaweedInstallRequest(
                        "nfs-client", "1Gi", "10Gi", "1Gi", 1, 1, 1, false, null)), "admin");

        ArgumentCaptor<PlatformComponentOperation> op = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(op.capture());
        // 表单留空 = 集群内地址（release 的 ns + fullnameOverride 决定）；平台的拨号地址不参与
        assertThat(op.getValue().getValuesSnapshot())
                .contains("\"s3Endpoint\":\""
                        + com.coding.platformapi.components.ComponentRecipeCatalog
                                .seaweedS3InClusterEndpoint() + "\"");
    }

    @Test
    void enablingTheSeaweedfsAdminUiCreatesItsSecretAndReferencesIt() {
        // chart 4.46+ 的 admin 绑 0.0.0.0 时没有口令会直接退出 —— 平台先生成凭证 Secret 再引用
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "seaweedfs")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.48.0",
                                Map.of("fullnameOverride", "seaweedfs"), Map.of())), List.of(),
                        false, false, false, false, null, false, null, true));

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(), null, null, null,
                null, null, null, new com.coding.platformapi.models.SeaweedInstallRequest(
                        "nfs-client", "1Gi", "30Gi", "10Gi", 1, 1, 1, true, null)), "admin");

        // 凭证 Secret 必须在 helm 之前就位
        verify(client, timeout(5000)).applySeaweedAdminSecret("c1", "platform-storage",
                "platform-seaweedfs-admin");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(java.util.List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue().get(0).getValues().toString())
                .contains("admin={enabled=true")
                .contains("existingSecret=platform-seaweedfs-admin")
                .contains("userKey=username")
                .contains("pwKey=password");
    }

    @Test
    void aMissingCalicoCidrIsRejectedBeforeInstalling() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        com.coding.platformapi.components.ComponentRecipeCatalog catalog =
                mock(com.coding.platformapi.components.ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                new com.coding.platformapi.components.ComponentRecipe("BUSINESS", List.of(
                        new com.coding.platformapi.components.ReleaseSpec(
                                "platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                                Map.of(), Map.of())), List.of(), false, false, false, true));

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "calico", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("Pod CIDR");
        verify(mapper, never()).insert(any());
    }

    @Test
    void abandonMarksARunningOperationAsCanceled() {
        // worker 随进程重启消失时，RUNNING 记录会一直占着并发锁；允许管理员主动中止解锁
        PlatformComponentOperation running = new PlatformComponentOperation();
        running.setId(16L);
        running.setStatus("RUNNING");
        when(mapper.selectByPrimaryKey(16L)).thenReturn(running);

        service().abandon(16L, "admin");

        ArgumentCaptor<PlatformComponentOperation> captor =
                ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("CANCELED");
        assertThat(captor.getValue().getMessage()).contains("中止").contains("admin");
        assertThat(captor.getValue().getFinishedAt()).isNotNull();
    }

    @Test
    void abandonRejectsAnOperationThatAlreadyFinished() {
        PlatformComponentOperation done = new PlatformComponentOperation();
        done.setId(16L);
        done.setStatus("SUCCESS");
        when(mapper.selectByPrimaryKey(16L)).thenReturn(done);

        assertThatThrownBy(() -> service().abandon(16L, "admin"))
                .hasMessageContaining("已结束");
        verify(mapper, never()).updateById(any());
    }

    @Test
    void listingOperationsAllowsTheFullThirtyMinuteCallBeforeReleasingStaleLocks() {
        PlatformComponentOperation stale = new PlatformComponentOperation();
        stale.setId(7L);
        stale.setStatus("RUNNING");
        when(mapper.selectStaleRunning(35)).thenReturn(List.of(stale));

        service().latestByCluster("c1");

        verify(mapper).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "UNKNOWN".equals(op.getStatus()) && op.getId().equals(7L)
                        && op.getMessage().contains("35 分钟") && op.getFinishedAt() != null));
    }

    // ==================== OTel 采集栈（批次一） ====================

    @Test
    void otelRequiresATempoEndpoint() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        OtelInstallRequest otel = baseOtel();
        otel.setTempoEndpoint(" ");
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("Tempo");
        verify(mapper, never()).insert(any());
    }

    @Test
    void otelSamplingAndReplicasAreValidated() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        OtelInstallRequest otel = baseOtel();
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        otel.setSamplingPercentage(0);
        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("采样率");

        otel.setSamplingPercentage(10);
        otel.setGatewayReplicas(0);
        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("副本数");

        verify(mapper, never()).insert(any());
    }

    @Test
    void otelInjectsCrObjectsOnlyIntoTheSecondOperatorPass() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(baseOtel());

        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("otel-operator"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        List<ReleaseInstallSpecDTO> dto = captor.getValue();
        assertThat(dto).hasSize(2);
        // 第一遍只装 CRD+operator，不能带 CR；带上就会在 Helm Build 阶段找不到 CRD
        assertThat(dto.get(0).getValues()).doesNotContainKey("extraObjects");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> extra =
                (List<Map<String, Object>>) dto.get(1).getValues().get("extraObjects");
        assertThat(extra).hasSize(7);
        assertThat(extra.toString()).contains("platform-instrumentation", "ClusterRoleBinding",
                "platform.ackcp.cloud/allocation-id", "platform-otel-gateway-collector")
                .contains("platform-otel-gateway").contains("platform-otel-sidecar").contains("4318");
    }

    @Test
    void otelSnapshotKeepsAddressesAndSecretRefsButNoCredentialValues() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(baseOtel());

        service().apply(req, "admin");

        ArgumentCaptor<PlatformComponentOperation> captor =
                ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(captor.capture());
        String snapshot = captor.getValue().getValuesSnapshot();
        assertThat(snapshot).contains("tempoEndpoint")
                .contains("es-es-elastic-user")
                .contains("\"samplingPercentage\":10")
                .doesNotContain("codingegg").doesNotContain("minio-secret");
    }

    @Test
    void esSecretMustLiveInMonitorWhenLogsAreEnabled() {
        // 表单上 ES 凭证不再给命名空间选择：所有 OTel 凭证统一放 monitor。
        // 后端也钉死，避免绕过 UI 后 collector 读到别的命名空间的 Secret。
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        OtelInstallRequest otel = baseOtel();
        otel.setLogsEnabled(true);
        otel.setEs(new EsConfig("https://es-es-http.default.svc:9200",
                new SecretRef("default", "es-es-elastic-user"), true));
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("monitor");
        verify(mapper, never()).insert(any());
    }

    @Test
    void tempoUsesHttpsForBareHostAndSkipsVerifyWhenAsked() {
        // MinIO 默认是 HTTPS（表单「传输方式」显式选择）；自签证书由「跳过 TLS 校验」开关控制。
        // 之前 values 里写死 insecure: true → Tempo 用明文连 HTTPS 端口，连接被断开后 CrashLoop，
        // helm --wait 一直等到超时，操作卡在 RUNNING。
        @SuppressWarnings("unchecked")
        Map<String, Object> s3 = captureTempoS3(new TempoStorageConfig(
                "192.168.31.80:9002", "tempo", new SecretRef("monitor", "minio-creds"), true, false));

        assertThat(s3).containsEntry("insecure", false);
        assertThat(s3).containsEntry("tls_insecure_skip_verify", true);
        assertThat(s3).containsEntry("endpoint", "192.168.31.80:9002");
    }

    @Test
    void tempoTransportComesFromTheFormEvenIfTheAddressHasAScheme() {
        // 地址里手滑写了 http:// 不该偷偷切换成明文：传输方式只认表单的显式选择，
        // scheme 只负责剥掉（Tempo 的 s3.endpoint 只接受 host:port）
        @SuppressWarnings("unchecked")
        Map<String, Object> s3 = captureTempoS3(new TempoStorageConfig(
                "http://192.168.31.80:9002", "tempo", new SecretRef("monitor", "minio-creds"), true, false));

        assertThat(s3).containsEntry("insecure", false);
        assertThat(s3).containsEntry("endpoint", "192.168.31.80:9002");
    }

    @Test
    void tempoTreatsAnHttpEndpointAsPlaintextForLegacyCallers() {
        // 不带 plaintext 字段的旧调用（或旧快照）：仍按 scheme 推断，避免明文 MinIO 被切成 HTTPS
        @SuppressWarnings("unchecked")
        Map<String, Object> s3 = captureTempoS3(new TempoStorageConfig(
                "http://minio.default.svc:9000", "tempo", new SecretRef("monitor", "minio-creds"), false, null));

        assertThat(s3).containsEntry("insecure", true);
        assertThat(s3).containsEntry("tls_insecure_skip_verify", false);
        assertThat(s3).containsEntry("endpoint", "minio.default.svc:9000");
    }

    /** 跑一次 MANAGEMENT 的 otel-operator 安装，取出 Tempo release 的 s3 段 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> captureTempoS3(TempoStorageConfig storage) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(storage);
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        service().apply(req, "admin");

        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("otel-operator"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        Map<String, Object> tempo = (Map<String, Object>) captor.getValue().get(1).getValues().get("tempo");
        Map<String, Object> storageNode = (Map<String, Object>) tempo.get("storage");
        Map<String, Object> trace = (Map<String, Object>) storageNode.get("trace");
        return (Map<String, Object>) trace.get("s3");
    }

    @Test
    void tempoStorageDefaultsToItsOwnBucketWithoutAPrefix() {
        // Tempo 不跟 Thanos 共用桶：外部地址模式下默认桶名就是 tempo，且不写 prefix（直接写桶根）
        // （2026-10-27 起 source 的默认值改成 PLATFORM，这条路要显式声明 EXTERNAL）
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        TempoStorageConfig storage = new TempoStorageConfig();
        storage.setSource(TempoStorageConfig.SOURCE_EXTERNAL);
        storage.setEndpoint("192.168.31.80:9002");
        storage.setCredentialSecret(new SecretRef("monitor", "minio-creds"));
        storage.setInsecureSkipVerify(true);
        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(storage);
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("otel-operator"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> tempo = (Map<String, Object>) captor.getValue().get(1).getValues().get("tempo");
        assertThat(tempo.toString()).contains("bucket=tempo");
        // 不写 prefix：Tempo 直接把 block 写在桶根，不再和 Thanos 的 thanos/ 前缀混在一起
        assertThat(tempo.toString()).doesNotContain("prefix");
    }

    @Test
    void theCollectorGatewayResourcesComeFromTheForm() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig("192.168.31.80:9002", "tempo",
                new SecretRef("monitor", "minio-creds"), true, false));
        otel.setGatewayCpuRequest("100m");
        otel.setGatewayMemoryRequest("128Mi");
        otel.setGatewayCpuLimit("2");
        otel.setGatewayMemoryLimit("3Gi");
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("otel-operator"), eq("INSTALL"),
                captor.capture());
        // 第二遍 operator release 带 extraObjects（gateway CR）
        String extraObjects = captor.getValue().get(2).getValues().get("extraObjects").toString();
        assertThat(extraObjects).contains("cpu=100m").contains("memory=128Mi")
                .contains("cpu=2").contains("memory=3Gi");
    }

    @Test
    void anInvalidCollectorGatewayResourceIsRejectedBeforeHelm() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));

        OtelInstallRequest otel = baseOtel();
        otel.setGatewayMemoryLimit("1G B");
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("资源写法不合法");
        verify(mapper, never()).insert(any());
    }

    @Test
    void tempoPersistenceCannotChangeOnAnInstalledCluster() {
        // StatefulSet 的 volumeClaimTemplates 不可变：改存储类/容量会让下发失败，这里先拒
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));

        PlatformComponentOperation prev = new PlatformComponentOperation();
        prev.setStatus("SUCCESS");
        prev.setValuesSnapshot("{\"platform-tempo\":{\"persistence\":{\"enabled\":true,"
                + "\"storageClassName\":\"nfs-client\",\"size\":\"20Gi\"}}}");
        when(mapper.selectLatestSuccess("c1", "otel-operator")).thenReturn(prev);

        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig("192.168.31.80:9002", "tempo",
                new SecretRef("monitor", "minio-creds"), true, false));
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "otel-operator", "EDIT", null,
                Map.of("persistence.size", "50Gi"));
        req.setOtel(otel);

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("volumeClaimTemplates");
        verify(mapper, never()).insert(any());
    }

    @Test
    void csiNfsRequiresTheServerAndShare() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "csi-driver-nfs")).thenReturn(0);

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "csi-driver-nfs", "INSTALL", null,
                Map.of("storageClass.parameters.server", "192.168.31.80"));

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("NFS 服务地址和导出目录");
        verify(mapper, never()).insert(any());
    }

    @Test
    void csiNfsStorageClassCannotChangeOnAnInstalledCluster() {
        // StorageClass 的 parameters / reclaimPolicy 不可变：不先拒，helm 会在中途失败。
        // 判据是集群里实际的存储类（不是快照），细分支见 CsiNfsStorageClassCheckTest
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "csi-driver-nfs")).thenReturn(0);
        com.coding.common.models.k8s.dto.StorageClassDTO live = new com.coding.common.models.k8s.dto.StorageClassDTO();
        live.setName("nfs-csi");
        live.setReclaimPolicy("Retain");
        live.setParameters(Map.of("server", "192.168.31.80", "share", "/data"));
        when(k8s.list(any(com.coding.common.models.k8s.dto.StorageClassDTO.class))).thenReturn(List.of(live));

        PlatformComponentOperation prev = new PlatformComponentOperation();
        prev.setStatus("SUCCESS");
        prev.setValuesSnapshot("{\"platform-csi-driver-nfs\":{\"storageClass\":{\"reclaimPolicy\":\"Retain\","
                + "\"parameters\":{\"server\":\"192.168.31.80\",\"share\":\"/data\"}}}}");
        when(mapper.selectLatestSuccess("c1", "csi-driver-nfs")).thenReturn(prev);

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "csi-driver-nfs", "EDIT", null,
                Map.of("storageClass.parameters.share", "/other"));

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("不可修改").hasMessageContaining("请先删除该存储类");
        verify(mapper, never()).insert(any());
    }

    @Test
    void csiNfsKeepsTheSnapshotClassOnReinstall() {
        // 第一遍不能写死 create=false：否则每次编辑都会先删快照类再建回来
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "csi-driver-nfs")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        PlatformComponentOperation prev = new PlatformComponentOperation();
        prev.setStatus("SUCCESS");
        prev.setToVersion("4.13.6");
        prev.setValuesSnapshot("{\"platform-csi-driver-nfs\":{\"volumeSnapshotClass\":{\"create\":true},"
                + "\"storageClass\":{\"reclaimPolicy\":\"Retain\","
                + "\"parameters\":{\"server\":\"192.168.31.80\",\"share\":\"/data\"}}}}");
        when(mapper.selectLatestSuccess("c1", "csi-driver-nfs")).thenReturn(prev);

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "csi-driver-nfs", "EDIT", null, Map.of());
        service().apply(req, "admin");

        org.mockito.ArgumentCaptor<PlatformComponentOperation> op =
                org.mockito.ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(op.capture());
        assertThat(op.getValue().getValuesSnapshot()).contains("\"create\":true");
    }

    @Test
    void tempoRetentionAndTlsModeGoIntoTheReleaseValues() {        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig("192.168.31.80:9002", "tempo",
                new SecretRef("monitor", "minio-creds"), true, false));
        otel.setTempoRetention("336h");
        otel.setTempoTlsMode("tls-skip-verify");
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("otel-operator"),
                org.mockito.ArgumentMatchers.eq("INSTALL"), captor.capture());
        List<ReleaseInstallSpecDTO> dto = captor.getValue();
        assertThat(dto).hasSize(3);
        @SuppressWarnings("unchecked")
        Map<String, Object> tempo = (Map<String, Object>) dto.get(1).getValues().get("tempo");
        assertThat(tempo).containsEntry("retention", "336h");
        assertThat(dto.get(2).getValues().get("extraObjects").toString())
                .contains("insecure_skip_verify=true");
    }

    @Test
    void otelSecretsAreWrittenBeforeHelm() {
        // Tempo/collector 的 Pod 会引用这两个 Secret：必须先生成，再跑 helm
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        OtelInstallRequest otel = baseOtel();
        otel.setLogsEnabled(true);
        otel.setTempoStorage(new TempoStorageConfig("192.168.31.80:9002", "tempo",
                new SecretRef("monitor", "minio-creds"), true, false));
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        service().apply(req, "admin");

        // 等 worker 跑完再验顺序（apply 是异步的）
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(client);
        inOrder.verify(client).applyTempoObjstore("c1", "monitor", "minio-creds",
                "monitor", "platform-tempo-objstore");
        inOrder.verify(client).applyOtelEsSecret("c1", "monitor", "es-es-elastic-user",
                "monitor", "platform-otel-es", "platform-otel-gateway");
        inOrder.verify(client).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void anUpgradeDoesNotInheritExtraObjectsIntoTheFirstOperatorPass() {
        // 两遍同名 release 的快照会互相覆盖；extraObjects 必须每次重建，
        // 否则第一遍（只装 CRD）会从历史快照里继承到 CR，重新踩 CRD 时序
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setId(1L);
        last.setToVersion("0.126.0");
        last.setValuesSnapshot(
                "{\"platform-otel-operator\":{\"extraObjects\":[{\"kind\":\"Instrumentation\"}]}}");
        when(mapper.selectLatestSuccess("c1", "otel-operator")).thenReturn(last);

        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "UPGRADE", null, Map.of());
        req.setOtel(baseOtel());
        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("otel-operator"),
                org.mockito.ArgumentMatchers.eq("UPGRADE"), captor.capture());
        assertThat(captor.getValue().get(0).getValues()).doesNotContainKey("extraObjects");
        assertThat(captor.getValue().get(1).getValues()).containsKey("extraObjects");
    }

    @Test
    void anOtelInstallAlsoCreatesTheIngressTelemetry() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(baseOtel());
        service().apply(req, "admin");

        verify(client, timeout(5000)).applyOtelTelemetry("c1", "istio-system",
                "platform-tracing-ingress", "external-gateway", 10, true);
    }

    @Test
    void anOtelServiceMonitorFailureDoesNotFailTheOperation() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.applyOtelServiceMonitor("c1", "monitor"))
                .thenThrow(new RuntimeException("没有 ServiceMonitor CRD"));

        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(baseOtel());
        service().apply(req, "admin");

        verify(client, timeout(5000)).applyOtelServiceMonitor("c1", "monitor");
        verify(mapper, timeout(5000)).updateById(org.mockito.ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
    }

    private static ComponentStatusDTO healthy(String code) {
        ComponentStatusDTO s = new ComponentStatusDTO();
        s.setCode(code);
        s.setState(ClusterComponentService.HEALTHY);
        return s;
    }

    // ==================== 镜像来源（2026-10-28） ====================

    /** 装上指定组件并抓它下发给 k8s-server 的 release 规格 */
    private List<ReleaseInstallSpecDTO> capturedComponentSpecs(String componentCode, String imageSource) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(mapper.countRunning("c1", componentCode)).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", componentCode, "INSTALL", null, Map.of());
        req.setImageSource(imageSource);
        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(3000)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        return specs.getValue();
    }

    private static final com.coding.platformapi.images.ImageRegistry HARBOR_REGISTRY =
            new com.coding.platformapi.images.ImageRegistry("harbor.ackcp.cloud", "platform");

    @Test
    void componentSpecsCarryThePlatformRegistryWhenSelected() {
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);

        List<ReleaseInstallSpecDTO> specs = capturedComponentSpecs("metrics-server", "PLATFORM");

        // 改写发生在 k8s-server（chart 默认 values 在那里）：这边只把仓库地址传下去
        assertThat(specs).allSatisfy(s -> {
            assertThat(s.getImageRegistryHost()).isEqualTo("harbor.ackcp.cloud");
            assertThat(s.getImageRegistryProject()).isEqualTo("platform");
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "PLATFORM")
    void newGpuInstallUsesConfiguredHarborByDefaultOrWhenSelected(String source) {
        gpuPreflight();
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);

        assertThat(capturedComponentSpecs("gpu-operator", source)).singleElement().satisfies(spec -> {
            assertThat(spec.getReleaseName()).isEqualTo(GpuOperatorPolicy.RELEASE);
            assertThat(spec.getImageRegistryHost()).isEqualTo(HARBOR_REGISTRY.host());
            assertThat(spec.getImageRegistryProject()).isEqualTo(HARBOR_REGISTRY.project());
        });
    }

    @Test
    void gpuOfficialSourceBypassesConfiguredHarbor() {
        gpuPreflight();
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);

        assertThat(capturedComponentSpecs("gpu-operator", "OFFICIAL")).singleElement().satisfies(spec -> {
            assertThat(spec.getImageRegistryHost()).isNull();
            assertThat(spec.getImageRegistryProject()).isNull();
        });
        verify(imageRegistry, never()).resolve("c1");
    }

    @Test
    void gpuInstallFallsBackToOfficialWhenHarborIsUnavailable() {
        gpuPreflight();

        assertThat(capturedComponentSpecs("gpu-operator", "PLATFORM")).singleElement().satisfies(spec -> {
            assertThat(spec.getImageRegistryHost()).isNull();
            assertThat(spec.getImageRegistryProject()).isNull();
        });
        verify(imageRegistry).resolve("c1");
    }

    @ParameterizedTest
    @CsvSource({
            "OFFICIAL,,OFFICIAL",
            "PLATFORM,,PLATFORM",
            "OFFICIAL,PLATFORM,PLATFORM",
            "PLATFORM,OFFICIAL,OFFICIAL"
    })
    void gpuUpgradeKeepsPreviousImageSourceUnlessExplicitlyChanged(String previous, String requested, String expected) {
        var p = gpuPreflight();
        p.setReleaseOwnership("PLATFORM");
        p.setOperatorOwnership("PLATFORM");
        var last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"platform-gpu-operator":{"driver":{"enabled":false},"gpuCluster":{"deployCR":true}},
                 "__platform":{"imageSource":"%s"}}
                """.formatted(previous));
        when(mapper.selectLatestSuccess("c1", "gpu-operator")).thenReturn(last);
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        var request = new ComponentApplyRequest("c1", "gpu-operator", "UPGRADE", null, Map.of());
        request.setImageSource(requested);

        service().apply(request, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("gpu-operator"), eq("UPGRADE"), specs.capture());
        assertThat(specs.getValue()).singleElement().extracting(ReleaseInstallSpecDTO::getImageRegistryHost)
                .isEqualTo("PLATFORM".equals(expected) ? HARBOR_REGISTRY.host() : null);
        var saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        var snapshot = tools.jackson.databind.json.JsonMapper.builder().build().readTree(saved.getValue().getValuesSnapshot());
        assertThat(snapshot.path("__platform").path("imageSource").asString()).isEqualTo(expected);
    }

    @Test
    void officialImageSourceSendsNoRegistry() {
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);

        List<ReleaseInstallSpecDTO> specs = capturedComponentSpecs("metrics-server", "OFFICIAL");

        assertThat(specs).allSatisfy(s -> assertThat(s.getImageRegistryHost()).isNull());
    }

    @Test
    void harborComponentAlwaysUsesOfficialImages() {
        // Harbor 的镜像不可能从 Harbor 自己拉：即使选了平台仓库也不带 registry
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("istio")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        ComponentApplyRequest req = harborRequest(new HarborInstallRequest("harbor.example.com"));
        req.setImageSource("PLATFORM");
        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(3000)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        assertThat(specs.getValue()).allSatisfy(s -> assertThat(s.getImageRegistryHost()).isNull());
    }

    // ==================== Harbor（2026-10-27；暴露方式 2026-10-27） ====================

    private static ComponentApplyRequest harborRequest(HarborInstallRequest install) {
        ComponentApplyRequest req = new ComponentApplyRequest();
        req.setClusterId("c1");
        req.setComponentCode("harbor");
        req.setAction("INSTALL");
        req.setHarbor(install);
        return req;
    }

    private String capturedHarborValues(HarborInstallRequest install) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("istio")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        service().apply(harborRequest(install), "admin");

        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(3000)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        return specs.getValue().get(0).getValues().toString();
    }

    @Test
    void harborRequiresAHostWithoutSchemeOrPath() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        // 留空不再算错：会取 platform.harbor.default-host（见 harborDefaultsFillHostAndCertificateFromConfig）
        for (String bad : new String[]{"http://harbor.example.com", "harbor.example.com/foo",
                "Harbor.Example.com", "harbor .example.com"}) {
            ComponentApplyRequest req = harborRequest(
                    new HarborInstallRequest("nodePort", bad, 30002, 80));
            assertThatThrownBy(() -> service().apply(req, "admin"))
                    .as(bad).hasMessageContaining("Harbor 访问地址");
        }
        verify(mapper, never()).insert(any());
    }

    @Test
    void anUnchangedHarborFormReusesTheLastSubmittedParametersWhenNoSuccessExists() {
        // 前端「没改动就不下发」Harbor 整组；没有成功记录时后端必须拿**上次提交**的参数兜底，
        // 否则原封不动点确定会被拒成「请填写 Harbor 访问地址」（2026-10-27 用户撞到）
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        PlatformComponentOperation failed = new PlatformComponentOperation();
        failed.setComponentCode("harbor");
        failed.setStatus("FAILED");
        failed.setValuesSnapshot("{\"__platform\":{\"harbor\":{\"exposeMode\":\"nodePort\","
                + "\"host\":\"10.0.0.5\",\"nodePort\":30002,\"port\":80,"
                + "\"databaseMode\":\"internal\",\"redisMode\":\"internal\"}}}");
        when(mapper.selectLatestAttempt("c1", "harbor")).thenReturn(failed);

        service().apply(harborRequest(null), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(3000)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        assertThat(specs.getValue().get(0).getValues().toString()).contains("http://10.0.0.5:30002");
    }

    @Test
    void harborRouteModeRejectsIpAndPort() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        assertThatThrownBy(() -> service().apply(harborRequest(
                new HarborInstallRequest("route", "10.0.0.5", 30002, 80)), "admin"))
                .hasMessageContaining("route 模式必须用域名");
        assertThatThrownBy(() -> service().apply(harborRequest(
                new HarborInstallRequest("route", "harbor.example.com:8080", 30002, 80)), "admin"))
                .hasMessageContaining("域名不能带端口");
    }

    // ---------- Harbor HTTPS（2026-10-28） ----------

    private static final String CRT_PEM = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----";
    private static final String KEY_PEM = "-----BEGIN RSA PRIVATE KEY-----\nMIIE\n-----END RSA PRIVATE KEY-----";

    @Test
    void harborHttpsOnRouteTerminatesTlsAtTheGateway() {
        HarborInstallRequest install = new HarborInstallRequest("route", "harbor.example.com", 30002, 80);
        install.setHttps(true);
        install.setTlsCert(CRT_PEM);
        install.setTlsKey(KEY_PEM);

        String values = capturedHarborValues(install);

        // externalURL 必须是 https（写错 = 登录成功但推拉失败）
        assertThat(values).contains("https://harbor.example.com");
        // HTTPRoute 必须只绑 443 那条 listener，否则 Harbor 在明文 80 上也暴露
        assertThat(values).contains("sectionName=harbor-https");
        // TLS 在网关终止：chart 自己的 tls.enabled 应为 false
        assertThat(values).contains("enabled=false");
        // 证书在 helm 之前写成 istio-system 的 Secret（Gateway 的 certificateRefs 只能同命名空间）
        verify(client, timeout(3000)).applyTlsSecret("c1", "istio-system", "harbor-tls", CRT_PEM, KEY_PEM);
        // 443 listener 以 merge 方式并进 external-gateway
        verify(client, timeout(3000)).ensureExternalGateway(
                org.mockito.ArgumentMatchers.eq("c1"),
                org.mockito.ArgumentMatchers.eq("istio-system"),
                org.mockito.ArgumentMatchers.eq("external-gateway"),
                org.mockito.ArgumentMatchers.eq("external-gateway"),
                org.mockito.ArgumentMatchers.argThat(list -> list.size() == 1
                        && "harbor-https".equals(list.get(0).getName())
                        && Integer.valueOf(443).equals(list.get(0).getPort())
                        && "harbor.example.com".equals(list.get(0).getHostname())
                        && "harbor-tls".equals(list.get(0).getTlsSecret())),
                org.mockito.ArgumentMatchers.eq(true));
    }

    /**
     * gateway 让出 443 后，Harbor 自己用 NodePort 443 + HTTPS 占住 443：地址里不能再出现 {@code :443}，
     * 否则镜像路径会变成 {@code harbor.example.com:443/...}（与既有引用不一致）。
     */
    @Test
    void harborHttpsOnNodePort443OmitsTheDefaultPort() {
        HarborInstallRequest install = new HarborInstallRequest("nodePort", "harbor.example.com", 30002, 80);
        install.setHttps(true);
        install.setHttpsPort(443);
        install.setHttpsNodePort(443);
        install.setTlsCert(CRT_PEM);
        install.setTlsKey(KEY_PEM);

        String values = capturedHarborValues(install);

        assertThat(values).contains("externalURL=https://harbor.example.com");
        assertThat(values).doesNotContain("harbor.example.com:443");
        // chart 的 Service 端口与 NodePort 都是 443，由 Harbor 自己的 nginx 终止 TLS
        assertThat(values).contains("port=443").contains("nodePort=443");
        // 不走网关：证书写到 harbor 命名空间，而不是 istio-system
        verify(client, timeout(3000)).applyTlsSecret("c1", "harbor", "harbor-tls", CRT_PEM, KEY_PEM);
        verify(harborRegistry, timeout(3000)).ensureAll("c1", "harbor.example.com", true, true);
    }

    @Test
    void harborHttpsRejectsAnIpHost() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        HarborInstallRequest install = new HarborInstallRequest("nodePort", "10.0.0.5", 30002, 80);
        install.setHttps(true);
        install.setTlsCert(CRT_PEM);
        install.setTlsKey(KEY_PEM);

        assertThatThrownBy(() -> service().apply(harborRequest(install), "admin"))
                .hasMessageContaining("必须用域名");
    }

    @Test
    void harborHttpsCertificateNeverEntersTheSnapshot() {
        HarborInstallRequest install = new HarborInstallRequest("route", "harbor.example.com", 30002, 80);
        install.setHttps(true);
        install.setTlsCert(CRT_PEM);
        install.setTlsKey(KEY_PEM);
        capturedHarborValues(install);

        org.mockito.ArgumentCaptor<PlatformComponentOperation> op =
                org.mockito.ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper, timeout(3000)).insert(op.capture());
        String snapshot = op.getValue().getValuesSnapshot();
        assertThat(snapshot).contains("\"https\":true");
        assertThat(snapshot).doesNotContain("BEGIN CERTIFICATE").doesNotContain("PRIVATE KEY");
    }

    /** 出网代理要真的写进 chart values，并且记进快照（否则下次没改动的重放会把它丢掉） */
    @Test
    void harborProxyReachesTheValuesAndTheSnapshot() {
        HarborInstallRequest install = new HarborInstallRequest("10.0.0.5");
        install.setHttpProxy("http://192.168.31.239:7890");

        String values = capturedHarborValues(install);
        assertThat(values).contains("httpProxy=http://192.168.31.239:7890")
                // HTTPS 代理留空 = 与 HTTP 代理同一个地址（Go 的 https 请求不会回退到 HTTP_PROXY）
                .contains("httpsProxy=http://192.168.31.239:7890")
                .contains("192.168.0.0/16");   // noProxy 留空时自动补内网

        ArgumentCaptor<PlatformComponentOperation> op = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper, timeout(3000)).insert(op.capture());
        assertThat(op.getValue().getValuesSnapshot())
                .contains("\"httpProxy\":\"http://192.168.31.239:7890\"");
    }

    @Test
    void harborRouteModeRequiresIstio() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of());
        assertThatThrownBy(() -> service().apply(harborRequest(
                new HarborInstallRequest("route", "harbor.example.com", 30002, 80)), "admin"))
                .hasMessageContaining("route 模式").hasMessageContaining("Istio").hasMessageContaining("重新探测");
        verify(mapper, never()).insert(any());
    }

    @Test
    void harborRouteRequiresThePlatformIngressEvenWhenIstiodIsHealthy() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        var row = new ComponentStatusDTO();
        row.setCode("istio");
        row.setState(ClusterComponentService.HEALTHY);
        row.setFeatureBlocks(Map.of("harbor-route", "缺少 external-gateway"));
        when(components.status("c1")).thenReturn(List.of(row));
        assertThatThrownBy(() -> service().apply(harborRequest(
                new HarborInstallRequest("route", "harbor.example.com", 30002, 80)), "admin"))
                .hasMessageContaining("external-gateway");
        verify(mapper, never()).insert(any());
    }

    @Test
    void harborNodePortIsTheDefaultAndBuildsTheExternalUrl() {
        // 1 参构造 = nodePort 默认模式 + NodePort 30002
        String values = capturedHarborValues(new HarborInstallRequest("10.0.0.5"));

        assertThat(values)
                .contains("type=nodePort")
                .contains("http://10.0.0.5:30002")
                .contains("30002")
                .doesNotContain("${harbor.host}");
        verify(client, timeout(3000)).applyHarborSecrets("c1", "harbor", "platform-harbor-secrets");
        // 平台调 Harbor API / 凭据 endpoint 都必须带端口
        verify(harborRegistry, timeout(3000)).ensureAll("c1", "10.0.0.5:30002", false, true);
    }

    @Test
    void harborReusesTheStorageClassOfAPvcLeftByAFailedInstall() {
        // chart 给 PVC 打了 resource-policy=keep：装失败后盘会留下。PVC 的存储类不可变，
        // 表单留空（跟随集群默认）时必须按盘上的值填回去 —— 否则 helm 的 SSA 把它抹成 null，
        // 直接 "spec is immutable after creation"（2026-10-27 真集群上就是这么失败的）
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        PersistentVolumeClaimDTO jobservice = new PersistentVolumeClaimDTO();
        jobservice.setName("harbor-jobservice");
        jobservice.setStorageClassName("nfs-client");
        when(k8s.list(any(PersistentVolumeClaimDTO.class))).thenReturn(List.of(jobservice));

        service().apply(harborRequest(new HarborInstallRequest("10.0.0.5")), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(3000)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        assertThat(specs.getValue().get(0).getValues().toString()).contains("nfs-client");
    }

    @Test
    void harborRejectsAStorageClassThatDiffersFromTheLeftoverPvc() {
        // 盘上已经是 nfs-client，表单却选了 cephfs：改不了，只能删盘或改回 —— 必须在下发前拒
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        PersistentVolumeClaimDTO registry = new PersistentVolumeClaimDTO();
        registry.setName("harbor-registry");
        registry.setStorageClassName("nfs-client");
        when(k8s.list(any(PersistentVolumeClaimDTO.class))).thenReturn(List.of(registry));

        ComponentApplyRequest req = harborRequest(new HarborInstallRequest("10.0.0.5"));
        req.setEditableValues(Map.of(
                "persistence.persistentVolumeClaim.registry.storageClass", "cephfs"));

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("harbor-registry")
                .hasMessageContaining("nfs-client");
        verify(mapper, never()).insert(any());
    }

    @Test
    void harborLoadBalancerModeUsesTheExternalPort() {        String values = capturedHarborValues(
                new HarborInstallRequest("loadBalancer", "10.0.0.6", 30002, 8080));

        assertThat(values)
                .contains("type=loadBalancer")
                .contains("http://10.0.0.6:8080")
                .contains("8080");
        verify(harborRegistry, timeout(3000)).ensureAll("c1", "10.0.0.6:8080", false, true);
    }

    @Test
    void harborRouteModeBuildsTheGatewayApiRoute() {
        String values = capturedHarborValues(
                new HarborInstallRequest("route", "harbor.example.com", 30002, 80));

        assertThat(values)
                .contains("type=route")
                .contains("http://harbor.example.com")
                .contains("external-gateway");
        verify(harborRegistry, timeout(3000)).ensureAll("c1", "harbor.example.com", false, true);
    }

    @Test
    void aFailedHarborTenantSyncStillRecordsTheInstallAsSuccess() {
        // 组件确实装好了（helm 成功、探测已装）。记成 FAILED 会让「上次成功」为空 ——
        // 编辑表单读不到当前值、版本列显示「—」（2026-10-27 用户撞到）。
        // 同步失败写进消息 + 日志，镜像项目面板里每个租户还有一行 ERROR，可单独重试
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(harborRegistry.ensureAll("c1", "10.0.0.5:30002", false, true))
                .thenThrow(new IllegalStateException("harbor unreachable"));

        service().apply(harborRequest(new HarborInstallRequest("10.0.0.5")), "admin");

        verify(mapper, timeout(3000)).updateById(org.mockito.ArgumentMatchers.argThat(o ->
                "SUCCESS".equals(o.getStatus())
                        && o.getMessage() != null
                        && o.getMessage().contains("镜像项目/凭据同步失败")
                        && o.getMessage().contains("harbor unreachable")));
    }

    @Test
    void harborExternalDatabaseAndRedisAreRenderedWithPlatformSecrets() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        HarborInstallRequest install = new HarborInstallRequest("10.0.0.5");
        install.setDatabaseMode("external");
        install.setDbHost("pg.internal");
        install.setDbPort(5432);
        install.setDbUsername("harbor");
        install.setDbName("registry");
        install.setDbSslMode("require");
        install.setDbPassword("db-pw");
        install.setRedisMode("external");
        install.setRedisAddr("redis.internal:6379");
        install.setRedisUsername("harbor");
        install.setRedisPassword("redis-pw");

        service().apply(harborRequest(install), "admin");

        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(3000)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        String values = specs.getValue().get(0).getValues().toString();
        assertThat(values)
                .contains("type=external")
                .contains("pg.internal")
                .contains("platform-harbor-external-db")
                .contains("redis.internal:6379")
                .contains("platform-harbor-external-redis")
                .contains("sslmode=require");
        verify(client, timeout(3000)).applyHarborExternalSecrets("c1", "harbor",
                true, "platform-harbor-external-db", "db-pw",
                true, "platform-harbor-external-redis", "harbor", "redis-pw");
    }

    @Test
    void harborExternalRequiresCredentialsOnInstall() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);

        HarborInstallRequest dbNoPw = new HarborInstallRequest("10.0.0.5");
        dbNoPw.setDatabaseMode("external");
        dbNoPw.setDbHost("pg.internal");
        dbNoPw.setDbUsername("harbor");
        assertThatThrownBy(() -> service().apply(harborRequest(dbNoPw), "admin"))
                .hasMessageContaining("外部数据库口令");

        HarborInstallRequest redisNoPw = new HarborInstallRequest("10.0.0.5");
        redisNoPw.setRedisMode("external");
        redisNoPw.setRedisAddr("redis.internal:6379");
        assertThatThrownBy(() -> service().apply(harborRequest(redisNoPw), "admin"))
                .hasMessageContaining("外部 Redis 口令");
    }

    @Test
    void harborExternalAddressesAreValidated() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);

        HarborInstallRequest noHost = new HarborInstallRequest("10.0.0.5");
        noHost.setDatabaseMode("external");
        noHost.setDbUsername("harbor");
        noHost.setDbPassword("pw");
        assertThatThrownBy(() -> service().apply(harborRequest(noHost), "admin"))
                .hasMessageContaining("外部数据库地址");

        HarborInstallRequest badAddr = new HarborInstallRequest("10.0.0.5");
        badAddr.setRedisMode("external");
        badAddr.setRedisAddr("redis.internal");
        badAddr.setRedisPassword("pw");
        assertThatThrownBy(() -> service().apply(harborRequest(badAddr), "admin"))
                .hasMessageContaining("外部 Redis 地址");
    }

    @Test
    void harborSwitchesToInternalOnlyWhileApplicationsArePaused() throws Exception {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setToVersion("1.19.4");
        last.setValuesSnapshot("""
                {"platform-harbor":{"database":{"type":"external","external":{"existingSecret":"old-db"}},
                  "redis":{"type":"external"},"core":{"replicas":2}},
                 "__platform":{"harbor":{"databaseMode":"external","dbHost":"pg.internal","dbUsername":"harbor",
                   "redisMode":"external","redisAddr":"redis.internal:6379"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "harbor")).thenReturn(last);

        ComponentApplyRequest req = harborRequest(new HarborInstallRequest("10.0.0.5"));
        req.setAction("UPGRADE");
        assertThatThrownBy(() -> service().apply(req, "admin")).hasMessageContaining("暂停");

        req.getHarbor().setMigrationPaused(true);
        assertThatThrownBy(() -> service().apply(req, "admin")).hasMessageContaining("暂停");

        HarborInstallRequest pause = new HarborInstallRequest("10.0.0.5");
        pause.setDatabaseMode("external");
        pause.setRedisMode("external");
        pause.setMigrationPaused(true);
        ComponentApplyRequest pauseRequest = harborRequest(pause);
        pauseRequest.setAction("UPGRADE");
        service().apply(pauseRequest, "admin");

        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(3000)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var values = json.valueToTree(specs.getValue().getFirst().getValues());
        assertThat(values.at("/database/type").asText()).isEqualTo("external");
        assertThat(values.at("/core/replicas").asInt(-1)).isZero();
        ArgumentCaptor<PlatformComponentOperation> operation = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(operation.capture());
        last.setValuesSnapshot(operation.getValue().getValuesSnapshot());

        service().apply(req, "admin");
        verify(client, timeout(3000).times(2)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        values = json.valueToTree(specs.getValue().getFirst().getValues());
        assertThat(values.at("/database/type").asText()).isEqualTo("internal");
        assertThat(values.at("/redis/type").asText()).isEqualTo("internal");
        assertThat(values.at("/database/external/existingSecret").asText()).isEmpty();
        for (String app : List.of("core", "registry", "jobservice")) {
            assertThat(values.at("/" + app + "/replicas").asInt(-1)).isZero();
        }
        verify(mapper, org.mockito.Mockito.times(2)).insert(operation.capture());
        last.setValuesSnapshot(operation.getValue().getValuesSnapshot());
        var snapshot = json.readTree(last.getValuesSnapshot());
        assertThat(snapshot.at("/__platform/harbor/migrationPaused").asBoolean()).isTrue();
        assertThat(snapshot.at("/platform-harbor/core/replicas").asInt()).isEqualTo(2);
        verify(harborRegistry, never()).refreshGcSchedule(anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());

        req.getHarbor().setMigrationPaused(false);
        service().apply(req, "admin");
        verify(client, timeout(3000).times(3)).applyComponent(anyString(), anyString(), anyString(), specs.capture());
        values = json.valueToTree(specs.getValue().getFirst().getValues());
        assertThat(values.at("/core/replicas").asInt()).isEqualTo(2);
        assertThat(values.at("/jobservice/replicas").isMissingNode()).isTrue();
        verify(harborRegistry, timeout(3000).times(1)).ensureAll("c1", "10.0.0.5:30002", false, false);
        verify(harborRegistry, timeout(3000).times(1)).refreshGcSchedule("c1", "10.0.0.5:30002", false);
    }

    @Test
    void harborUpgradeReportsGcAndTenantFailuresIndependentlyWithoutLeakingGcResponse() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("test-cluster");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        var last = new PlatformComponentOperation();
        last.setToVersion("1.19.4");
        last.setValuesSnapshot("{}");
        when(mapper.selectLatestSuccess("c1", "harbor")).thenReturn(last);
        when(harborRegistry.ensureAll("c1", "10.0.0.5:30002", false, false))
                .thenThrow(new IllegalStateException("tenant sync"));
        when(harborRegistry.refreshGcSchedule("c1", "10.0.0.5:30002", false))
                .thenThrow(new IllegalStateException("secret response"));
        var req = harborRequest(new HarborInstallRequest("10.0.0.5"));
        req.setAction("UPGRADE");
        service().apply(req, "admin");
        verify(mapper, timeout(3000)).updateById(org.mockito.ArgumentMatchers.argThat(o ->
                "SUCCESS".equals(o.getStatus()) && o.getMessage().contains("GC 定时任务刷新失败")
                        && o.getMessage().contains("tenant sync") && !o.getMessage().contains("secret response")));
    }

    @Test
    void harborCannotSwitchToExternalOnUpgrade() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(mapper.countRunning("c1", "harbor")).thenReturn(0);
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setStatus("SUCCESS");
        last.setToVersion("1.19.4");
        last.setValuesSnapshot("{\"__platform\":{\"harbor\":{\"exposeMode\":\"nodePort\","
                + "\"host\":\"10.0.0.5\",\"nodePort\":30002,\"port\":80,"
                + "\"databaseMode\":\"internal\",\"redisMode\":\"internal\"}}}");
        when(mapper.selectLatestSuccess("c1", "harbor")).thenReturn(last);

        HarborInstallRequest install = new HarborInstallRequest("10.0.0.5");
        install.setDatabaseMode("external");
        install.setDbHost("pg.internal");
        install.setDbUsername("harbor");
        install.setDbPassword("pw");
        ComponentApplyRequest req = harborRequest(install);
        req.setAction("UPGRADE");

        assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("只能在首次安装时选择");
    }

    private static OtelInstallRequest baseOtel() {
        OtelInstallRequest o = new OtelInstallRequest();
        o.setTempoEndpoint("platform-tempo.monitor.svc:4317");
        o.setSamplingPercentage(10);
        o.setGatewayReplicas(1);
        o.setLogsEnabled(false);
        o.setEs(new EsConfig("https://es-es-http.default.svc:9200",
                new SecretRef("monitor", "es-es-elastic-user"), true));
        return o;
    }

    private static com.coding.common.models.k8s.dto.ComponentInstallResultDTO successResult() {
        var r = new com.coding.common.models.k8s.dto.ComponentInstallResultDTO();
        r.setSuccess(true);
        var s = new com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO();
        s.setReleaseName("platform-metrics-server");
        s.setStatus("SUCCESS");
        r.setReleases(List.of(s));
        return r;
    }

    private static com.coding.common.models.k8s.dto.ComponentInstallResultDTO failureResult() {
        var r = successResult();
        r.setSuccess(false);
        r.setMessage("预检失败：values path not found");
        r.getReleases().get(0).setStatus("FAILED");
        return r;
    }

    // ---------- Tempo 存储来源：平台对象存储（默认）/ 外部地址 ----------

    @Test
    void tempoStorageDefaultsToPlatformObjectStorage() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        ObjectStorageBucketView bucket = new ObjectStorageBucketView();
        bucket.setId("obk_tempo");
        bucket.setClusterId("c1");
        bucket.setBucket("t-25c6a969-tempo");
        when(objectStorage.s3Endpoint("c1")).thenReturn("http://seaweedfs-s3.platform-storage:8333");
        when(objectStorage.listBuckets(eq("c1"), any())).thenReturn(List.of(bucket));
        when(objectStorage.issueCredential(any(), anyString()))
                .thenReturn(new ObjectCredentialDTO("AK-TEMPO", "SK-TEMPO"));

        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig());   // source 留空 = 默认平台对象存储
        req.setOtel(otel);

        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                eq("c1"), eq("otel-operator"), eq("INSTALL"), captor.capture());

        @SuppressWarnings("unchecked")
        Map<String, Object> s3 = captor.getValue().stream()
                .map(r -> r.getValues())
                .filter(v -> v.get("tempo") instanceof Map)
                .map(v -> (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>)
                        ((Map<String, Object>) v.get("tempo")).get("storage")).get("trace")).get("s3"))
                .findFirst().orElseThrow();
        // 地址取集群的 S3 连接地址（scheme 剥掉），桶是平台拼出来的全名，传输是明文
        assertThat(s3).containsEntry("endpoint", "seaweedfs-s3.platform-storage:8333")
                .containsEntry("bucket", "t-25c6a969-tempo")
                .containsEntry("insecure", true);

        // 凭据是本次刚发放的：直接下发，不去读来源 Secret；桶已存在就不再建
        verify(client).applyTempoObjstore("c1", null, null, "monitor", "platform-tempo-objstore",
                "AK-TEMPO", "SK-TEMPO");
        verify(objectStorage, never()).createBucket(any(), anyString());
    }

    @Test
    void tempoPlatformStorageSnapshotKeepsSourceAndTheLogicalBucket() {
        // 编辑表单靠 __platform.otel.tempoStorage.source 决定显示「平台对象存储」还是「外部地址」；
        // 漏记 source 会让表单回填成外部地址（2026-10-30 用户实报）。
        // 桶要分开记：bucketName 是表单用的逻辑名（tempo），bucket 是平台拼出的真实全名。
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        ObjectStorageBucketView bucket = new ObjectStorageBucketView();
        bucket.setId("obk_tempo");
        bucket.setBucket("t-25c6a969-tempo");
        when(objectStorage.s3Endpoint("c1")).thenReturn("http://seaweedfs-s3.platform-storage:8333");
        when(objectStorage.listBuckets(eq("c1"), any())).thenReturn(List.of(bucket));
        when(objectStorage.issueCredential(any(), anyString()))
                .thenReturn(new ObjectCredentialDTO("AK-TEMPO", "SK-TEMPO"));

        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig());
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        service().apply(req, "admin");

        ArgumentCaptor<PlatformComponentOperation> captor =
                ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(captor.capture());
        assertThat(captor.getValue().getValuesSnapshot())
                .contains("\"source\":\"PLATFORM\"")
                .contains("\"bucketName\":\"tempo\"")
                .contains("\"bucket\":\"t-25c6a969-tempo\"");
    }

    @Test
    void aLegacySnapshotWithoutSourceStillResolvesThePlatformBucket() {
        // 2026-10-30 之前的快照没有 source / bucketName：只能按「凭证是平台发的 + 桶名是平台拼的」反推。
        // 反推后必须用剥掉前缀的逻辑名去找桶 —— 把全名当逻辑名会建出 t-xxx-t-xxx-tempo 的新桶，
        // Tempo 指向新桶 = 历史 trace 全"消失"。
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        PlatformComponentOperation prev = new PlatformComponentOperation();
        prev.setStatus("SUCCESS");
        prev.setValuesSnapshot("{\"__platform\":{\"otel\":{"
                + "\"tempoEndpoint\":\"platform-tempo.monitor.svc:4317\","
                + "\"samplingPercentage\":10,\"gatewayReplicas\":1,\"logsEnabled\":false,"
                + "\"tempoStorage\":{\"endpoint\":\"seaweedfs-s3.platform-storage:8333\","
                + "\"bucket\":\"t-25c6a969-tempo\","
                + "\"credentialSecret\":{\"namespace\":\"monitor\",\"name\":\"platform-tempo-objstore\"},"
                + "\"insecureSkipVerify\":true,\"plaintext\":true},"
                + "\"es\":{\"endpoint\":\"https://es:9200\"}}}}");
        when(mapper.selectLatestSuccess("c1", "otel-operator")).thenReturn(prev);

        ObjectStorageBucketView bucket = new ObjectStorageBucketView();
        bucket.setId("obk_tempo");
        bucket.setBucket("t-25c6a969-tempo");
        when(objectStorage.s3Endpoint("c1")).thenReturn("http://seaweedfs-s3.platform-storage:8333");
        when(objectStorage.listBuckets(eq("c1"), any())).thenReturn(List.of(bucket));
        when(objectStorage.issueCredential(any(), anyString()))
                .thenReturn(new ObjectCredentialDTO("AK-TEMPO", "SK-TEMPO"));

        // 没改动的编辑：表单不会下发 otel，后端只用上次成功的快照
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "EDIT", null, Map.of());

        service().apply(req, "admin");

        verify(objectStorage, never()).createBucket(any(), anyString());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                eq("c1"), eq("otel-operator"), eq("EDIT"), captor.capture());
        assertThat(captor.getValue().get(1).getValues().toString())
                .contains("t-25c6a969-tempo")
                .doesNotContain("t-25c6a969-t-25c6a969-tempo");
    }

    @Test
    void tempoStorageExternalModeStillRequiresTheCredentialSecret() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));

        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        OtelInstallRequest otel = baseOtel();
        TempoStorageConfig storage = new TempoStorageConfig();
        storage.setSource(TempoStorageConfig.SOURCE_EXTERNAL);
        storage.setEndpoint("192.168.31.80:9002");
        storage.setBucket("tempo");
        storage.setPlaintext(false);
        otel.setTempoStorage(storage);
        req.setOtel(otel);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("凭证 Secret");
    }

    /** Harbor 出网代理：给了代理就补一份 noProxy（集群内 + 内网），否则 Harbor 连自己的 DB 也走代理 */
    @Test
    void harborProxyValuesDefaultNoProxyToClusterAndIntranet() {
        HarborInstallRequest req = new HarborInstallRequest();
        req.setHost("harbor.ackcp.cloud");
        req.setHttpProxy(" http://192.168.31.239:7890 ");
        req.setHttpsProxy("http://192.168.31.239:7890");

        Map<String, Object> proxy = ComponentInstallService.harborProxyValues(req);

        assertThat(proxy).containsEntry("httpProxy", "http://192.168.31.239:7890")
                .containsEntry("httpsProxy", "http://192.168.31.239:7890");
        assertThat((String) proxy.get("noProxy"))
                .contains("harbor.ackcp.cloud").contains(".cluster.local").contains("192.168.0.0/16");

        req.setNoProxy("127.0.0.1,localhost");
        assertThat(ComponentInstallService.harborProxyValues(req))
                .containsEntry("noProxy", "127.0.0.1,localhost");

        assertThat(ComponentInstallService.harborProxyValues(new HarborInstallRequest())).isEmpty();
    }

    /** 走 istio（route）时不该再带 NodePort 段：三种暴露方式只写选中的那一段 */
    @Test
    void harborExposeValuesOnlyEmitTheSelectedMode() {
        HarborInstallRequest route = new HarborInstallRequest();
        route.setExposeMode("route");
        route.setHost("harbor.ackcp.cloud");
        route.setHttps(true);

        Map<String, Object> expose = ComponentInstallService.harborExposeValues(route);

        assertThat(expose).containsKeys("type", "tls", "route")
                .doesNotContainKeys("nodePort", "loadBalancer");
        @SuppressWarnings("unchecked")
        Map<String, Object> tls = (Map<String, Object>) expose.get("tls");
        assertThat(tls).containsEntry("enabled", false);   // TLS 在网关终止，Harbor 自己仍是 HTTP
        @SuppressWarnings("unchecked")
        Map<String, Object> viaRoute = (Map<String, Object>) expose.get("route");
        assertThat(viaRoute.toString()).contains("sectionName=harbor-https");

        Map<String, Object> nodePort =
                ComponentInstallService.harborExposeValues(new HarborInstallRequest("nodePort", "10.0.0.5", 30002, 80));
        assertThat(nodePort).containsKeys("type", "nodePort").doesNotContainKeys("route", "loadBalancer");
    }

    /** 表单留空 = 用配置：域名取 default-host，证书取 tls-cert-file/tls-key-file */
    @Test
    void harborDefaultsFillHostAndCertificateFromConfig(@TempDir Path dir) throws Exception {
        Path cert = dir.resolve("harbor.pem");
        Path key = dir.resolve("harbor.key");
        Files.writeString(cert, "CERT-PEM");
        Files.writeString(key, "KEY-PEM");

        ComponentInstallService svc = service();
        svc.harborDefaultHost = "harbor.ackcp.cloud";
        svc.harborTlsCertFile = cert.toString();
        svc.harborTlsKeyFile = key.toString();

        HarborInstallRequest out = new HarborInstallRequest();
        out.setExposeMode("route");
        out.setHttps(true);
        svc.applyHarborDefaults(out);

        assertThat(out.getHost()).isEqualTo("harbor.ackcp.cloud");
        assertThat(out.getTlsCert()).isEqualTo("CERT-PEM");
        assertThat(out.getTlsKey()).isEqualTo("KEY-PEM");
    }

    /** 证书文件配了却读不到：直接报路径，别等到 helm 那步才发现 Secret 没写上 */
    @Test
    void missingCertificateFileFailsWithThePath(@TempDir Path dir) {
        ComponentInstallService svc = service();
        svc.harborTlsCertFile = dir.resolve("nope.pem").toString();

        HarborInstallRequest out = new HarborInstallRequest();
        out.setExposeMode("route");
        out.setHttps(true);

        assertThatThrownBy(() -> svc.applyHarborDefaults(out))
                .hasMessageContaining("nope.pem");
    }
}

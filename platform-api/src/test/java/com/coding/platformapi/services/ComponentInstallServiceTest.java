package com.coding.platformapi.services;

import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.app.NodePortUseDTO;
import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.platformapi.models.ComponentUninstallPreview;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.common.models.k8s.dto.StorageClassDTO;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareExposeMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.data.models.system.PlatformMiddlewareExpose;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.HboneWindows;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.components.ValueTemplate;
import com.coding.platformapi.components.install.CalicoInstallHandler;
import com.coding.platformapi.components.install.CertManagerInstallHandler;
import com.coding.platformapi.components.install.ComponentInstallHandler.Prepared;
import com.coding.platformapi.components.install.ComponentInstallHandler;
import com.coding.platformapi.components.install.CsiNfsInstallHandler;
import com.coding.platformapi.components.install.GpuInstallHandler;
import com.coding.platformapi.components.install.HarborInstallHandler;
import com.coding.platformapi.components.install.HarborValues;
import com.coding.platformapi.components.install.InstallForm;
import com.coding.platformapi.components.install.InstallHistory;
import com.coding.platformapi.components.install.InstallTask;
import com.coding.platformapi.components.install.InstallTelemetry;
import com.coding.platformapi.components.install.IstioInstallHandler;
import com.coding.platformapi.components.install.LonghornInstallHandler;
import com.coding.platformapi.components.install.MetricsServerInstallHandler;
import com.coding.platformapi.components.install.OtelInstallHandler;
import com.coding.platformapi.components.install.PrometheusInstallHandler;
import com.coding.platformapi.components.install.SeaweedInstallHandler;
import com.coding.platformapi.components.install.TektonInstallHandler;
import com.coding.platformapi.images.ImageRegistry;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.CalicoInstallRequest;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.EsConfig;
import com.coding.platformapi.models.HarborInstallRequest;
import com.coding.platformapi.models.IstioHttpsInstallRequest;
import com.coding.platformapi.models.ObjectStorageBucketView;
import com.coding.platformapi.models.OtelInstallRequest;
import com.coding.platformapi.models.SeaweedInstallRequest;
import com.coding.platformapi.models.SecretRef;
import com.coding.platformapi.models.TempoStorageConfig;
import com.coding.platformapi.models.ThanosInstallRequest;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.json.JsonMapper;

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

/** 验证安装参数、镜像来源和组件操作的状态反馈。 */
class ComponentInstallServiceTest {

    private final PlatformComponentOperationMapper mapper = mock(PlatformComponentOperationMapper.class);
    private final K8sComponentClient client = mock(K8sComponentClient.class);
    private final ClusterService clusterService = mock(ClusterService.class);
    private final ClusterComponentService components = mock(ClusterComponentService.class);
    private final HarborRegistryService harborRegistry = mock(HarborRegistryService.class);
    private final ObjectStorageService objectStorage = mock(ObjectStorageService.class);
    private final TenantService tenantService = mock(TenantService.class);
    private final ImageRegistryService imageRegistry =
            mock(ImageRegistryService.class);
    private final K8sClient k8s =
            mock(K8sClient.class);
    private final IngressPortService ingressPorts = mock(IngressPortService.class);
    private final K8sAppClient appClient = mock();
    private final PlatformAppServiceMapper appServices = mock();
    private final PlatformMiddlewareExposeMapper middleware = mock();
    private final NodePortAllocator nodePorts = new NodePortAllocator(appClient, appServices, middleware);
    private final IngressListenerSync ingressListeners = mock(IngressListenerSync.class);
    private final StorageClassService storageClasses = mock(StorageClassService.class);
    private final ComponentAuthorization authorization = mock();
    private final K8sClusterMapper clusterRows = mock();

    private final AtomicReference<List<PlatformComponentOperation>> currentOperations = new AtomicReference<>(List.of());

    @BeforeEach
    void insertReturnsAnId() {
        // 每个测试集群都有独立生命周期行，可卸载组件的安装与卸载均先锁定当前集群。
        when(clusterRows.lockLifecycle(anyString())).thenAnswer(call -> call.getArgument(0));
        // OTel 的证书依赖可并发卸载。探测与页面状态使用同一组测试数据，运行中记录要能被工作线程重读。
        when(components.probeDependencies("c1")).thenAnswer(call -> components.status("c1"));
        AtomicReference<String> insertedCode = new AtomicReference<>();
        when(mapper.selectLatestPerComponent("c1")).thenAnswer(call -> currentOperations.get());
        doAnswer(call -> {
            PlatformComponentOperation row = call.getArgument(0);
            if ("RUNNING".equals(row.getStatus())) {
                PlatformComponentOperation running = new PlatformComponentOperation();
                running.setId(row.getId());
                running.setComponentCode(insertedCode.get());
                running.setStatus("RUNNING");
                currentOperations.set(List.of(running));
            }
            return 1;
        }).when(mapper).updateById(any(PlatformComponentOperation.class));
        // MyBatis 的 useGeneratedKeys 在真实 DB 上回填 id；mock 必须模拟这件事
        doAnswer(inv -> {
            insertedCode.set(inv.getArgument(0, PlatformComponentOperation.class).getComponentCode());
            inv.getArgument(0, PlatformComponentOperation.class).setId(1L);
            return 1;
        }).when(mapper).insert(any());
        // 默认：Harbor 的租户项目同步成功（单个用例要失败时再覆盖）
        // 默认：镜像仓库未配置 → 不改写（既有用例的期望值保持不变；要测改写时单独 stub）
        when(imageRegistry.resolve(anyString()))
                .thenReturn(ImageRegistry.OFFICIAL);
        when(harborRegistry.ensureAll(anyString(), anyString(),
                ArgumentMatchers.anyBoolean(),
                ArgumentMatchers.anyBoolean()))
                .thenReturn(new HarborRegistryService.SyncResult("c1", "harbor.example.com",
                        List.of(), 0));
    }

    private ComponentInstallService service() {
        return service(new ComponentRecipeCatalog());
    }

    private ComponentInstallService service(ComponentRecipeCatalog catalog) {
        return service(catalog, "");
    }

    private ComponentInstallService service(ComponentRecipeCatalog catalog, String token) {
        String gateways = "http://gateway:8090/api/alert/webhook,https://gateway.example/api/alert/webhook,"
                + "http://prev:8090/api/alert/webhook";
        PrometheusInstallHandler monitoring = new PrometheusInstallHandler(k8s, client, mapper, gateways, token);
        InstallTelemetry telemetry = new InstallTelemetry(mapper, client);
        GpuInstallHandler gpu = new GpuInstallHandler(client, mapper);
        LonghornInstallHandler longhorn = new LonghornInstallHandler(clusterService, imageRegistry, client);
        // 使用真实处理器，测试只替换数据库、集群客户端和外部服务。
        Map<String, ComponentInstallHandler> handlers = Map.ofEntries(
                Map.entry("metrics-server", new MetricsServerInstallHandler()),
                Map.entry("cert-manager", new CertManagerInstallHandler()),
                Map.entry("gpu-operator", gpu), Map.entry("longhorn", longhorn),
                Map.entry("prometheus-operator", monitoring), Map.entry("tekton", new TektonInstallHandler(mapper)),
                Map.entry("calico", new CalicoInstallHandler(client)), Map.entry("harbor", harborHandler("", "")),
                Map.entry("seaweedfs", new SeaweedInstallHandler(storageClasses, client)),
                Map.entry("csi-driver-nfs", new CsiNfsInstallHandler(k8s, mapper)),
                Map.entry("istio", new IstioInstallHandler(
                        client, ingressPorts, nodePorts, ingressListeners, telemetry)),
                Map.entry("otel-operator", new OtelInstallHandler(client, objectStorage, tenantService, telemetry, mapper)));
        ComponentOperationGuard guard = new ComponentOperationGuard(mapper, clusterRows, catalog, clusterService, components);
        ComponentUninstallService uninstalls = new ComponentUninstallService(mapper, client, catalog, clusterService,
                handlers, guard);
        return new ComponentInstallService(mapper, client, catalog, clusterService, components, imageRegistry,
                authorization, storageClasses, gpu, longhorn, telemetry, handlers, guard, uninstalls);
    }

    private HarborInstallHandler harborHandler(String cert, String key) {
        return new HarborInstallHandler(components, storageClasses, k8s, client, harborRegistry,
                "harbor.ackcp.cloud", cert, key);
    }

    @Test
    void componentImagesReportTheSelectedRegistryGateWithoutRecheckingPerComponent() {
        HarborInstallLocator.Gate warning = new HarborInstallLocator.Gate(null, "Harbor 部分就绪");
        ImageRegistryService.PlatformSource source = new ImageRegistryService.PlatformSource("管理集群 Harbor", warning);
        when(imageRegistry.platformSource("biz")).thenReturn(source);
        assertThat(service().platformImageSource("biz")).isEqualTo(source);
        verify(imageRegistry).platformSource("biz");
        verify(imageRegistry, never()).platformIssue("biz");
    }

    private GpuOperatorPreflightDTO gpuPreflight() {
        GpuOperatorPreflightDTO p = new GpuOperatorPreflightDTO();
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

    @Test
    void longhornPlanIsSavedAndOnlyApprovedInputsCanReachTheAdapter() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        Map<String, Object> plan =
                Map.of("nodes", List.of("node1", "node2"), "diskPath", "/mnt/longhorn", "replicas", 2, "reservedPercentage", 10);
        service().apply(new ComponentApplyRequest("c1", "longhorn", "INSTALL", null,
                Map.of("longhorn", plan, "persistence.defaultClass", true)), "admin");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> actual = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("longhorn"), eq("INSTALL"), actual.capture());
        ReleaseInstallSpecDTO release = actual.getValue().getFirst();
        assertThat(release.getReleaseName()).isEqualTo("platform-longhorn");
        assertThat(release.getValues()).isEqualTo(Map.of("platformLonghorn", plan));
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getValuesSnapshot()).contains("platformLonghorn", "/mnt/longhorn");
    }

    @Test
    void longhornRejectsRemovingNodesAndUnconfirmedUninstall() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        PlatformComponentOperation previous = new PlatformComponentOperation();
        previous.setAction("INSTALL");
        previous.setValuesSnapshot("""
                {"platform-longhorn":{"platformLonghorn":{"nodes":["a","b"],"diskPath":"/mnt/lh","replicas":1,"reservedPercentage":10}}}
                """);
        when(mapper.selectLatestSuccess("c1", "longhorn")).thenReturn(previous);
        ComponentInstallService svc = service();
        Map<String, Object> plan =
                Map.of("nodes", List.of("a"), "diskPath", "/mnt/lh", "replicas", 1, "reservedPercentage", 10);
        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest("c1", "longhorn", "UPGRADE", null,
                Map.of("longhorn", plan)), "admin")).hasMessageContaining("只能增加");
        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest("c1", "longhorn", "UNINSTALL", null,
                Map.of()), "admin")).hasMessageContaining("确认");
        verify(mapper, never()).insert(any());
    }

    @Test
    void onlyDraWithExclusiveAllocationCanInstall() {
        GpuOperatorPreflightDTO p = gpuPreflight();
        p.setDraAvailable(false);
        assertThat(GpuOperatorPolicy.helmBlock(p)).contains("DRA");
        p.setDraAvailable(true);
        p.setAllocationConflict(true);
        assertThat(GpuOperatorPolicy.helmBlock(p)).contains("GPUCluster");
        assertThat(GpuOperatorPolicy.reusable(p)).isFalse();
    }

    @Test
    void gpuExternalReuseRecordsEvidenceWithoutHelmAndBlocksDirectInstall() {
        GpuOperatorPreflightDTO p = gpuPreflight();
        p.setPluginState("EXTERNAL");
        p.setReportedGpuNodes(1);
        ComponentInstallService svc = service();
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null, Map.of());
        assertThatThrownBy(() -> svc.apply(req, "admin")).hasMessageContaining("复用");
        req.setAction("REUSE");
        assertThat(svc.apply(req, "admin")).isEqualTo(1L);
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getAction()).isEqualTo("REUSE");
        assertThat(saved.getValue().getToVersion()).isNull();
        assertThat(saved.getValue().getValuesSnapshot()).contains("__gpuPreflight", "EXTERNAL");
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void gpuPreflightFailsClosedForIncompleteScopeOrRestrictedNamespace() {
        GpuOperatorPreflightDTO p = gpuPreflight();
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null, Map.of());
        p.getUnknownScopes().add("list daemonsets");
        assertThatThrownBy(() -> service().apply(req, "admin")).hasMessageContaining("探测不完整");
        p.getUnknownScopes().clear();
        p.setNamespacePolicy("RESTRICTED");
        assertThatThrownBy(() -> service().apply(req, "admin")).hasMessageContaining("特权");
        verify(mapper, never()).insert(any());
    }

    @Test
    void gpuInstallOnMixedConsumerAndA100NodesReusesExternalNfdAndKeepsPerNodeDriverDetection() {
        GpuOperatorPreflightDTO p = gpuPreflight();
        p.setNfdOwnership("EXTERNAL");
        GpuOperatorPreflightDTO.NodeEvidence geforce = new GpuOperatorPreflightDTO.NodeEvidence();
        geforce.setName("rtx");
        geforce.setOs("linux");
        geforce.setRuntime("containerd://2.1.0");
        geforce.setProduct("NVIDIA-GeForce-RTX-4090");
        geforce.setDiscovery("DISCOVERED");
        NodeGpuDTO.Owner hostDriver = new NodeGpuDTO.Owner();
        hostDriver.setObserved("EXTERNAL");
        geforce.setDriver(hostDriver);
        GpuOperatorPreflightDTO.NodeEvidence a100 = new GpuOperatorPreflightDTO.NodeEvidence();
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
        Map<String, Object> values = actual.getValue().getFirst().getValues();
        assertThat(((Map<?,?>) values.get("driver")).get("enabled")).isEqualTo(true);
        assertThat(values.get("gpuCluster")).isEqualTo(Map.of("deployCR", true));
        assertThat(values.get("nfd")).isEqualTo(Map.of("enabled", false));
        assertThat(values).doesNotContainKeys("containerdConfig", "containerdSocket");
    }

    @Test
    void nodeWithDisabledDriverDoesNotConstrainOtherNodesDriverOsImage() {
        GpuOperatorPreflightDTO p = gpuPreflight();
        GpuOperatorPreflightDTO.NodeEvidence skipped = new GpuOperatorPreflightDTO.NodeEvidence();
        skipped.setName("geforce");
        skipped.setOs("linux");
        skipped.setRuntime("containerd://2.1");
        skipped.setDiscovery("DISCOVERED");
        skipped.setOsImage("Ubuntu 24.04");
        NodeGpuDTO.Owner driver = new NodeGpuDTO.Owner();
        driver.setExpected("NOT_DEPLOYED");
        skipped.setDriver(driver);
        skipped.setSkipDriver(true);
        GpuOperatorPreflightDTO.NodeEvidence target = new GpuOperatorPreflightDTO.NodeEvidence();
        target.setName("a100");
        target.setOs("linux");
        target.setRuntime("containerd://2.1");
        target.setDiscovery("DISCOVERED");
        target.setOsImage("Ubuntu 22.04");
        p.setNodes(List.of(target, skipped));

        Map<String, Object> values = Map.<String, Object>of("driver", Map.of("enabled", true,"nvidiaDriverCRD", Map.of("enabled",true)),
                "nfd", Map.of("enabled", true), "gpuCluster", Map.of("deployCR",true), "clusterPolicy", Map.of("deployCR",false));
        assertThat(GpuOperatorPolicy.valuesBlock(p, values)).isNull();
        skipped.setSkipDriver(false);
        assertThat(GpuOperatorPolicy.valuesBlock(p, values)).contains("OS");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void gpuReinstallRebuildsDraValuesFromEditableSettingsOnly(boolean previousSuccess) throws Exception {
        gpuPreflight(); // The old release has already been uninstalled.
        PlatformComponentOperation previous = new PlatformComponentOperation();
        previous.setValuesSnapshot("""
                {"platform-gpu-operator":{
                  "driver":{"enabled":false,"version":"old-driver"},
                  "nfd":{"enabled":false},"toolkit":{"enabled":true},
                  "devicePlugin":{"enabled":true},"mig":{"strategy":"none"},"migManager":{"enabled":false},
                  "containerdConfig":"/old/config.toml","containerdSocket":"/old/containerd.sock",
                  "operator":{"upgradeCRD":true,"cleanupCRD":true}},
                 "__platform":{"imageSource":"PLATFORM"}}
                """);
        if (previousSuccess) {
            when(mapper.selectLatestSuccess("c1", "gpu-operator")).thenReturn(previous);
        }
        else {
            when(mapper.selectLatestAttempt("c1", "gpu-operator")).thenReturn(previous);
        }
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        service().apply(new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null,
                Map.of("nfd.enabled", true)), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("gpu-operator"), eq("INSTALL"), releases.capture());
        ReleaseInstallSpecDTO spec = releases.getValue().getFirst();
        assertThat(spec.getImageRegistryHost()).isEqualTo(HARBOR_REGISTRY.host());
        Map<String, Object> values = spec.getValues();
        assertThat(values).containsOnlyKeys("driver", "nfd", "gpuCluster", "clusterPolicy", "operator", "draDriver");
        assertThat(values.get("driver")).isEqualTo(Map.of("enabled", false,
                "nvidiaDriverCRD", Map.of("enabled", true, "deployDefaultCR", true)));
        assertThat(values.get("nfd")).isEqualTo(Map.of("enabled", true));
        assertThat(values.get("gpuCluster")).isEqualTo(Map.of("deployCR", true));
        assertThat(values.get("clusterPolicy")).isEqualTo(Map.of("deployCR", false));
        assertThat(values.get("operator")).isEqualTo(Map.of("upgradeCRD", true));
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        JsonMapper json = JsonMapper.builder().build();
        assertThat(json.readTree(saved.getValue().getValuesSnapshot()).path("platform-gpu-operator"))
                .isEqualTo(json.valueToTree(values));
    }

    @Test
    void gpuUpgradeAndFailedInstallRetryKeepExplicitFalseValues() {
        GpuOperatorPreflightDTO p = gpuPreflight();
        p.setReleaseOwnership("PLATFORM");
        p.setOperatorOwnership("PLATFORM");
        p.setNfdOwnership("EXTERNAL");
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"platform-gpu-operator":{"driver":{"enabled":false},"nfd":{"enabled":false}}}
                """);
        when(mapper.selectLatestSuccess("c1", "gpu-operator")).thenReturn(last, (PlatformComponentOperation) null);
        when(mapper.selectLatestAttempt("c1", "gpu-operator")).thenReturn(last);
        when(mapper.countAttempted("c1", "gpu-operator")).thenReturn(1);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentInstallService svc = service();
        for (String action : List.of("UPGRADE", "INSTALL")) {
            svc.apply(new ComponentApplyRequest("c1", "gpu-operator", action, null, Map.of()), "admin");
            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.forClass(List.class);
            verify(client, timeout(5000)).applyComponent(eq("c1"), eq("gpu-operator"), eq(action), releases.capture());
            // 旧版 GPU 快照没有镜像来源，升级和失败后重试都保留官方源。
            assertThat(releases.getValue().getFirst().getImageRegistryHost()).isNull();
            Map<String, Object> values = releases.getValue().getFirst().getValues();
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
        // 合并和渲染时必须保留 primary 标记，否则操作记录会写成 1.6.2，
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
                ArgumentMatchers.<Map<String, String>>any()))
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
                ArgumentMatchers.<Map<String, String>>any());
        // 发布前核对的监听与实际下发相同，其他发布不携带网关参数。
        assertThat(gatewayRelease.getGatewayListeners()).isEqualTo(listeners.getValue());
        assertThat(specs.getValue()).filteredOn(r -> r != gatewayRelease)
                .allSatisfy(r -> assertThat(r.getGatewayListeners()).isNull());
        // 15021 仅 Service（不监听）；80 → HTTP；443 → TLS Passthrough
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getPort)
                .containsExactly(80, 443);
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getProtocol)
                .containsExactly("HTTP", "TLS");
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getTlsMode)
                .containsExactly(null, "Passthrough");
    }

    private ComponentApplyRequest istioRequest(IstioHttpsInstallRequest input) {
        // 编辑网关和连接参数的场景已有平台安装尝试，单独测试无归属时的拒绝。
        when(mapper.countAttempted("c1", "istio")).thenReturn(1);
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "istio", "EDIT", null, Map.of());
        req.setIstioHttps(input);
        return req;
    }

    private void previousIstioHttps() {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setValuesSnapshot("""
                {"__platform":{"istioHttps":{"hostname":"previous.example.com","secretName":"previous-tls"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(op);
    }

    @Test
    void allowsCertificateRenewalOnTheSameHostname() {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setValuesSnapshot("""
                {"__platform":{"istioHttps":{"hostname":"ackcp.cloud","secretName":"ackcp-cloud-tls"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(op);
        ComponentApplyRequest req =
                istioRequest(new IstioHttpsInstallRequest(" ACKCP.CLOUD ", "ackcp-cloud-tls", CRT_PEM, KEY_PEM));
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(AppGatewayHttps.DEFAULTS)))
                .thenReturn(true);
        service().apply(req, "admin");
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                completed -> "SUCCESS".equals(completed.getStatus())));
        verify(client).applyIstioHttps("c1", AppGatewayHttps.DEFAULTS, CRT_PEM, KEY_PEM);
    }

    @Test
    void istioUploadsAfterHelmThenUpdatesGatewayAndAllExistingHttpsNamespaces() {
        previousIstioHttps();
        AppGatewayHttps.Settings settings = AppGatewayHttps.DEFAULTS;
        ComponentApplyRequest req =
                istioRequest(new IstioHttpsInstallRequest(" ACKCP.CLOUD ", "ackcp-cloud-tls", CRT_PEM, KEY_PEM));
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(settings))).thenReturn(true);
        when(ingressPorts.httpsNamespaces("c1")).thenReturn(List.of("orders", "accounts"));

        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        InOrder order = Mockito.inOrder(client, ingressListeners);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        order.verify(client).applyComponent(eq("c1"), eq("istio"), eq("EDIT"), specs.capture());
        order.verify(client).applyIstioHttps("c1", settings, CRT_PEM, KEY_PEM);
        order.verify(client).ensureExternalGateway(eq("c1"), eq("istio-system"), eq("external-gateway"),
                eq("external-gateway"), any(), any(), eq(settings));
        order.verify(ingressListeners).sync("c1", "orders");
        order.verify(ingressListeners).sync("c1", "accounts");

        JsonMapper json = JsonMapper.builder().build();
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        String snapshot = saved.getValue().getValuesSnapshot();
        tools.jackson.databind.JsonNode current = json.readTree(snapshot).path("__platform").path("istioHttps");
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
        ComponentApplyRequest req = istioRequest(null);
        AppGatewayHttps.Settings saved = new AppGatewayHttps.Settings("previous.example.com", "previous-tls");
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(saved))).thenReturn(true);

        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        verify(mapper).insert(ArgumentMatchers.argThat(op ->
                op.getValuesSnapshot().contains("previous-tls") && op.getValuesSnapshot().contains("previous.example.com")));
        verify(client, never()).applyIstioHttps(any(), any(), any(), any());
        verify(ingressPorts, never()).httpsNamespaces(any());
    }

    @Test
    void istioExplicitExistingSecretIsCheckedWithoutUploadingPem() {
        previousIstioHttps();
        ComponentApplyRequest req = istioRequest(new IstioHttpsInstallRequest(null, "previous-tls", " ", null));
        AppGatewayHttps.Settings settings = new AppGatewayHttps.Settings("previous.example.com", "previous-tls");
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), eq(settings))).thenReturn(true);

        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        verify(client).applyIstioHttps("c1", settings, null, null);
        verify(ingressPorts, never()).httpsNamespaces(any());
    }

    @Test
    void istioRejectsIncompleteOrUnsafeHttpsInputBeforeWritingAnOperation() {
        for (IstioHttpsInstallRequest input : List.of(
                new IstioHttpsInstallRequest(null, null, CRT_PEM, null),
                new IstioHttpsInstallRequest(null, null, "", KEY_PEM),
                new IstioHttpsInstallRequest(null, "other", CRT_PEM, KEY_PEM),
                new IstioHttpsInstallRequest("https://bad.host", null, null, null),
                new IstioHttpsInstallRequest(null, "other-ns/tls", null, null))) {
            ComponentApplyRequest req = istioRequest(input);
            assertThatThrownBy(() -> service().apply(req, "admin"))
                    .isInstanceOf(CloudPlatformException.class)
                    .hasMessageNotContaining("BEGIN");
        }
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    private static List<Map<String, Object>> invalidGatewayRows() {
        return List.of(
                Map.of("name", "harbor-https", "port", 80, "listener", "HTTP"),
                Map.of("name", "web", "port", 80, "targetPort", "web", "listener", "HTTP"),
                Map.of("name", "web", "port", 80, "targetPort", 65536, "listener", "HTTP"),
                Map.of("name", "web", "port", 80, "targetPort", 80.5, "listener", "HTTP"),
                Map.of("name", "web", "port", 80, "targetPort", 20001, "listener", "HTTP"),
                Map.of("name", "web", "port", 80, "protocol", "UDP", "listener", "HTTP"),
                Map.of("name", "web", "port", 80, "listener", "UDP"),
                Map.of("name", "web", "port", 80, "listener", "HTTPS"),
                Map.of("name", "web", "port", 80, "listener", "HTTPS", "tlsMode", "Passthrough"));
    }

    /** 表单中能确定的监听错误不得等到 Helm 改完 Service 才暴露。 */
    @ParameterizedTest
    @MethodSource("invalidGatewayRows")
    void invalidGatewayRowsStopBeforeSavingOrDispatching(Map<String, Object> row) {
        ComponentApplyRequest request = istioRequest(null);
        request.setEditableValues(Map.of("service.ports", List.of(row)));
        assertThatThrownBy(() -> service().apply(request, "admin")).isInstanceOf(CloudPlatformException.class);
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    /** 两个不同的 Service 端口不能在同一目标端口声明重复的 HTTP 监听。 */
    @Test
    void gatewayConflictsAreCheckedOnTargetPorts() {
        ComponentApplyRequest request = istioRequest(null);
        request.setEditableValues(Map.of("service.ports", List.of(
                Map.of("name", "web", "port", 80, "targetPort", 8080, "listener", "HTTP"),
                Map.of("name", "other", "port", 81, "targetPort", 8080, "listener", "HTTP"))));
        assertThatThrownBy(() -> service().apply(request, "admin"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("8080");
        verify(mapper, never()).insert(any());
    }

    /** 只有 Service 转发的行可以使用命名端口，关闭端口池后需要显式通知执行面清理旧监听。 */
    @Test
    void serviceOnlyIstioClearsOldListenersWithoutRejectingNamedServiceTargets() throws InterruptedException {
        ComponentApplyRequest request = istioRequest(null);
        Map<String, Object> disabled = new HashMap<>();
        disabled.put("from", null);
        disabled.put("to", null);
        request.setEditableValues(Map.of("platform.ingressPortPool", disabled, "service.ports", List.of(
                Map.of("name", "health", "port", 15021, "targetPort", "status", "listener", ""))));
        submitAndWait(service(), request);
        completedOperation("SUCCESS");
        verify(client).clearExternalGatewayListeners("c1", "istio");
    }

    /** 端口池仍依赖父网关时，不能把所有端口改成仅 Service。 */
    @Test
    void cannotClearLastListenerWithApplicationPool() {
        ComponentApplyRequest request = istioRequest(null);
        request.setEditableValues(Map.of("service.ports", List.of(
                Map.of("name", "health", "port", 15021, "listener", ""))));
        assertThatThrownBy(() -> service().apply(request, "admin"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("端口池");
        verify(mapper, never()).insert(any());
    }

    /** Gateway API 暂未安装时保留 Helm 成功状态，给用户可见的补救提示。 */
    @Test
    void missingGatewayCrdIsReportedInSuccessfulOperation() throws InterruptedException {
        submitAndWait(service(), istioRequest(null));
        assertThat(completedOperation("SUCCESS").getMessage()).contains("external-gateway", "Gateway API");
    }

    @Test
    void istioFailureDoesNotPersistSensitiveErrorsOrApplyGateway() {
        ComponentApplyRequest req = istioRequest(new IstioHttpsInstallRequest(null, null, CRT_PEM, KEY_PEM));
        doThrow(new IllegalStateException(KEY_PEM)).when(client).applyIstioHttps(any(), any(), any(), any());
        service().apply(req, "admin");
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("证书")
                        && !op.getMessage().contains("MIIE") && op.getLogTail() == null));
        verify(client, never()).ensureExternalGateway(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void istioGatewayFailureWithInheritedSettingsFailsOperation() {
        previousIstioHttps();
        ComponentApplyRequest req = istioRequest(null);
        service().apply(req, "admin");
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("external-gateway")));
        verify(ingressPorts, never()).httpsNamespaces(any());
    }

    @Test
    void istioRecordsFailedSyncAfterTryingEveryHttpsNamespace() {
        previousIstioHttps();
        ComponentApplyRequest req =
                istioRequest(new IstioHttpsInstallRequest("new.example.org", "new-tls", null, null));
        when(client.ensureExternalGateway(any(), any(), any(), any(), any(), any(), any())).thenReturn(true);
        when(ingressPorts.httpsNamespaces("c1")).thenReturn(List.of("first", "second"));
        doThrow(new IllegalArgumentException(KEY_PEM)).when(ingressListeners).sync("c1", "first");
        service().apply(req, "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("ListenerSet")
                        && !op.getMessage().contains("MIIE")));
        verify(ingressListeners).sync("c1", "second");
    }

    @Test
    void istioPemIsAcceptedFromJsonButNeverSerializedBack() {
        JsonMapper json = JsonMapper.builder().build();
        ComponentApplyRequest request = json.readValue("""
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
        // 编辑网关和连接参数的场景已有平台安装尝试，单独测试无归属时的拒绝。
        when(mapper.countAttempted("c1", "istio")).thenReturn(1);
        // 2026-11-12：100 × 4MiB > 16MiB（Istio 默认）就是 movie 看视频卡死全站的配置，不能下发
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);

        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest("c1", "istio", "EDIT", null,
                Map.of(HboneWindows.ZTUNNEL_STREAMS_KEY, "100",
                        HboneWindows.ZTUNNEL_CONNECTION_KEY,
                        String.valueOf(16 * 1024 * 1024))), "admin"))
                .hasMessageContaining("必须小于整条连接的缓冲上限");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void istioHboneWindowsReachHelmAsStringsEvenWhenSentAsNumbers() {
        // 编辑网关和连接参数的场景已有平台安装尝试，单独测试无归属时的拒绝。
        when(mapper.countAttempted("c1", "istio")).thenReturn(1);
        // chart 把 env 写成 value: "{{ $val }}"：数字到 Helm 是 float64，268435456 会变成 2.68435456e+08
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "istio")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);

        service().apply(new ComponentApplyRequest("c1", "istio", "EDIT", null,
                Map.of(HboneWindows.ISTIOD_CONNECTION_KEY, 512L * 1024 * 1024,
                        HboneWindows.ZTUNNEL_STREAMS_KEY, 8)), "admin");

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
                ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);

        service().apply(new ComponentApplyRequest("c1", "istio", "UPGRADE", null, Map.of()), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<GatewayListenerDTO>> listeners = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).ensureExternalGateway(eq("c1"), eq("istio-system"),
                eq("external-gateway"), eq("external-gateway"), listeners.capture(),
                ArgumentMatchers.<Map<String, String>>any());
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
                ArgumentMatchers.<Map<String, String>>any()))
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
                ArgumentMatchers.<Map<String, String>>any());
        assertThat(listeners.getValue()).extracting(GatewayListenerDTO::getPort)
                .containsExactly(80);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shrinkingOrDisablingPoolWithActivePortsRejected(boolean disable) {
        // 缩小端口池时，新范围之外还有应用在用的端口 → 拒绝并逐条列出（否则那些应用会静默断流）
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(new PlatformComponentOperation());
        PlatformIngressPort used = new PlatformIngressPort();
        used.setAppId("shop");
        used.setServiceKey("api");
        used.setPort(20500);
        IngressPortService.PortRange range = disable ? null : new IngressPortService.PortRange(20000, 20099);
        when(ingressPorts.activeOutside("c1", range))
                .thenReturn(List.of(used));

        HashMap<String, Integer> pool = new HashMap<String, Integer>();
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
        NodePortUseDTO use = new NodePortUseDTO();
        use.setNamespace(namespace);
        use.setName(name);
        use.setNodePort(port);
        return use;
    }

    @ParameterizedTest
    @CsvSource({"other,external-gateway", "istio-system,other"})
    void expandingGatewayPoolRejectsAnotherServiceBeforeStartingHelm(String namespace, String name) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"external-gateway":{"platform":{"ingressPortPool":{"from":32180,"to":32180}}}}
                """);
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(last);
        when(appClient.usedNodePorts("c1")).thenReturn(List.of(
                occupied("istio-system", "external-gateway", 32180), occupied(namespace, name, 32181)));
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "istio", "UPGRADE", null,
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
            PlatformAppService draft = new PlatformAppService();
            draft.setDesiredJson("""
                    {"expose":"nodeport","nodePort":32180}
                    """);
            when(appServices.selectNodePortServicesInCluster("c1")).thenReturn(List.of(draft));
        } else {
            PlatformMiddlewareExpose endpoint = new PlatformMiddlewareExpose();
            endpoint.setNodePort(32180);
            when(middleware.selectNodePortsInCluster("c1")).thenReturn(List.of(endpoint));
        }
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "istio", "INSTALL", null,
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
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "istio", "INSTALL", null, Map.of(
                "service.ports", List.of(Map.of("name", "https", "port", 443, "nodePort", 30443))));

        ComponentInstallService service = service();
        assertThatThrownBy(() -> service.apply(req, "admin"))
                .hasMessageContaining("30443")
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> assertThat(e.getCode()).isEqualTo(10054));
        verify(mapper, never()).insert(any());

        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(client.ensureExternalGateway(anyString(), anyString(), anyString(), anyString(), any(),
                ArgumentMatchers.<Map<String, String>>any()))
                .thenReturn(true);
        assertThat(service.apply(req, "admin")).isEqualTo(1L);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("istio"), eq("INSTALL"), any());
    }

    @Test
    void gatewayCannotStartWhenTheClusterPortListIsUnavailable() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.selectLatestSuccess("c1", "istio")).thenReturn(new PlatformComponentOperation());
        when(appClient.usedNodePorts("c1")).thenThrow(new IllegalStateException("unavailable"));
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "istio", "UPGRADE", null, Map.of());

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
                ArgumentMatchers.<Map<String, String>>any())).thenReturn(true);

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
                ArgumentMatchers.<Map<String, String>>any())).thenReturn(true);
        Map<String, Object> cleared = new HashMap<>();
        cleared.put("from", null);
        cleared.put("to", null);

        service().apply(new ComponentApplyRequest("c1", "istio", "INSTALL", null,
                Map.of("platform.ingressPortPool", cleared)), "admin");

        verify(appClient, never()).usedNodePorts(anyString());
        verify(client, timeout(5000)).ensureExternalGateway(eq("c1"), eq("istio-system"),
                eq("external-gateway"), eq("external-gateway"), any(),
                ArgumentMatchers.<Map<String, String>>isNull());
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

    /** 验证安装运行成功后的状态写入与后续刷新。 */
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
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
    }

    @Test
    void aSuccessfulUpgradePreservesTheOfflineNodeNotice() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countAttempted("c1", "metrics-server")).thenReturn(1);
        ComponentInstallResultDTO result = successResult();
        result.setMessage("节点 gpu-node1 离线，恢复后请检查组件状态。");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(result);

        service().apply(new ComponentApplyRequest(
                "c1", "metrics-server", "UPGRADE", null, Map.of()), "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus()) && result.getMessage().equals(op.getMessage())));
    }

    @Test
    void revocationAfterQueueingCancelsBeforeApplyingAnything() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        Mockito.doThrow(new ComponentAuthorization.Denied("当前账号已无权管理集群组件"))
                .when(authorization).checkBearer(any(), ArgumentMatchers.eq(false));
        service().apply(new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()), "admin");
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "CANCELED".equals(op.getStatus()) && op.getMessage().contains("已无权")
                        && op.getLogTail().contains("platform-metrics-server：未执行")));
        verify(client, Mockito.never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void partialRevocationShowsWhatRanAndWhatWasSkipped() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentInstallResultDTO result = successResult();
        ReleaseStatusDTO skipped = new ReleaseStatusDTO();
        skipped.setReleaseName("next");
        skipped.setStatus("SKIPPED");
        skipped.setMessage("当前账号已无权管理集群组件");
        result.setSuccess(false);
        result.setMessage("next 未执行（当前账号已无权管理集群组件）");
        result.setReleases(List.of(result.getReleases().getFirst(), skipped));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(result);
        service().apply(new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()), "admin");
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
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

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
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
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("metrics-server"),
                ArgumentMatchers.eq("UPGRADE"), captor.capture());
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

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().length() == 1000));
    }

    @Test
    void aConcurrentInsertIsRejectedWithAFriendlyMessage() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        Mockito.doThrow(new DuplicateKeyException("dup")).when(mapper).insert(any());

        assertThatThrownBy(() -> service().apply(new ComponentApplyRequest(
                "c1", "metrics-server", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("正在执行");
    }

    @Test
    void theWorkerCarriesTheRequestersAuthorization() {
        // 真实故障：worker 在虚拟线程里跑，没有请求上下文 → k8s-server 401 → 操作 FAILED
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.countRunning("c1", "metrics-server")).thenReturn(0);
        AtomicReference<String> seen = new AtomicReference<>();
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenAnswer(inv -> {
            seen.set(K8sServerGateway.delegatedAuthorization());
            return successResult();
        });

        MockHttpServletRequest request =
                new MockHttpServletRequest();
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer from-user");
        RequestContextHolder.setRequestAttributes(
                new ServletRequestAttributes(request));
        try {
            service().apply(new ComponentApplyRequest(
                    "c1", "metrics-server", "INSTALL", null, Map.of()), "admin");

            verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                    op -> "SUCCESS".equals(op.getStatus())));
            assertThat(seen.get()).isEqualTo("Bearer from-user");
        } finally {
            RequestContextHolder.resetRequestAttributes();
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("prometheus", Map.of("prometheusSpec", Map.of(
                                        "externalLabels", Map.of("cluster_name", "${cluster.name}"),
                                        "ruleSelectorNilUsesHelmValues", false))),
                                Map.of("prometheus.prometheusSpec.retention", "10d")))).build());

        service(catalog).apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL",
                null, Map.of("prometheus.prometheusSpec.retention", "30d")), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                ArgumentMatchers.eq("c1"), ArgumentMatchers.eq("prometheus-operator"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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
        // 超大的 Calico CRD 必须保留清单下发模式，退回 Helm 会触发 release Secret 大小限制。
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "calico")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-calico-crds", "tigera-operator", "projectcalico-crds", "v3.33.0",
                                Map.of(), Map.of())
                                .withApplyMode(ReleaseSpec.APPLY_SERVER_SIDE))).build());

        service(catalog).apply(new ComponentApplyRequest("c1", "calico", "INSTALL", null, Map.of()), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                ArgumentMatchers.eq("c1"), ArgumentMatchers.eq("calico"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
        assertThat(captor.getValue().get(0).getApplyMode())
                .isEqualTo(ReleaseSpec.APPLY_SERVER_SIDE);
    }

    @Test
    void thanosRetentionBelowThanosMinimumsIsRejectedBeforeHelm() {
        // 2026-10-20 实锤：三档保留期都填 1d 时 helm 装成功，但 compactor 启动即崩
        // （raw resolution must be higher than ... (40 hours)）。必须在下发 helm 之前拒掉
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "prometheus-operator")).thenReturn(0);
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(),
                                Map.of("compactor.retention.resolutionRaw", "30d",
                                        "compactor.retention.resolution5m", "90d",
                                        "compactor.retention.resolution1h", "365d")))).build());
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(),
                                Map.of("compactor.retention.resolutionRaw", "30d",
                                        "compactor.retention.resolution5m", "90d",
                                        "compactor.retention.resolution1h", "365d")))).build());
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))),
                                Map.of()))).build());

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("thanos.receive.url");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    private ComponentInstallService alertingService() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentRecipeCatalog catalog = mock(ComponentRecipeCatalog.class);
        ReleaseSpec release = new ReleaseSpec(
                "platform-kps", "monitor", "prometheus-operator", "92.10.1", Map.of(), Map.of());
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(release)).platformAlerting(true).build());
        return service(catalog, "Bearer sd");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://gateway:8090/api/alert/webhook", "https://gateway.example/api/alert/webhook"})
    void successfulInstallAppendsClusterIdAndStripsBearerPrefix(String webhook) {
        alertingService().apply(new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null, Map.of(), webhook), "admin");

        verify(client, timeout(5000)).applyPlatformAlerting("c1", "monitor", webhook + "?clusterId=c1", "sd");
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
    }

    @Test
    void aFailedPlatformAlertingMarksTheOperationFailedWithAClearMessage() {
        doThrow(new RuntimeException("subjectaccessreviews forbidden"))
                .when(client).applyPlatformAlerting(anyString(), anyString(), anyString(), anyString());

        alertingService().apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "http://gateway:8090/api/alert/webhook"), "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "FAILED".equals(op.getStatus()) && op.getMessage().contains("组件已安装")
                        && op.getMessage().contains("告警联动") && !op.getMessage().contains("subjectaccessreviews")));
    }

    @Test
    void aMissingWebhookUrlIsRejectedBeforeInstalling() {
        ComponentInstallService svc = alertingService();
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))),
                                Map.of())))
                        .thanosRemoteWrite(true).build());

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                null, "http://thanos:9999/receive"), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        Object remoteWrite = captor.getValue().get(0).getValues().get("remoteWrite");
        assertThat(remoteWrite.toString()).contains("http://thanos:9999/receive").doesNotContain("default:19291");
    }

    @Test
    void aMissingThanosUrlIsRejectedBeforeInstalling() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of(), Map.of())))
                        .thanosRemoteWrite(true).build());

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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))),
                                Map.of())))
                        .platformAlerting(true)
                        .thanosRemoteWrite(true).build());

        ComponentInstallService svc = service(catalog, "sd");

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "UPGRADE", null, Map.of()), "admin");

        verify(client, timeout(5000)).applyPlatformAlerting(
                ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("monitor"),
                ArgumentMatchers.eq("http://prev:8090/api/alert/webhook?clusterId=c1"),
                ArgumentMatchers.eq("sd"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("prometheus", Map.of("prometheusSpec", Map.of(
                                        "externalLabels", Map.of("cluster_name", "${cluster.name}")))),
                                Map.of(
                                        "prometheus.prometheusSpec.retention", "15d",
                                        "prometheus.prometheusSpec.storageSpec"
                                                + ".volumeClaimTemplate.spec.storageClassName", "",
                                        "prometheus.prometheusSpec.storageSpec"
                                                + ".volumeClaimTemplate.spec.resources.requests.storage", "50Gi")))).build());

        service(catalog).apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL",
                null, null), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                ArgumentMatchers.eq("c1"), ArgumentMatchers.eq("prometheus-operator"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                ComponentRecipe.builder("MANAGEMENT", List.of(
                        new ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(), Map.of())))
                        .thanosInstall(true).build());

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest("c1", "prometheus-operator",
                "INSTALL", null, null, null, null, new ThanosInstallRequest(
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                ComponentRecipe.builder("MANAGEMENT", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1", Map.of(), Map.of()),
                        new ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(), Map.of()))).build());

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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                ComponentRecipe.builder("MANAGEMENT", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                                Map.of("prometheus", Map.of("prometheusSpec", Map.of(
                                        "remoteWrite", List.of(Map.of("url", "${thanos.receive.url}"))))),
                                Map.of()),
                        new ReleaseSpec(
                                "platform-thanos", "monitor", "thanos", "0.47.2", Map.of(), Map.of())))
                        .thanosRemoteWrite(true)
                        .thanosInstall(true)
                        .thanosReceiveDefault("http://platform-thanos-receive.monitor.svc:10908/api/v1/receive").build());

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, null, null, null,
                new ThanosInstallRequest(
                        "monitor", "minio-creds", "minio.default.svc:9000", "thanos", false)), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                ArgumentMatchers.eq("c1"), ArgumentMatchers.eq("prometheus-operator"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("tekton", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                                Map.of(
                                        "operator", Map.of("autoInstallComponents", false),
                                        "extraObjects", List.of(Map.of(
                                                "kind", "TektonConfig",
                                                "spec", Map.of("profile", "${tekton.profile}")))),
                                Map.of())))
                        .tektonProfile(true).build());

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "tekton", "INSTALL", null, null);
        req.setTektonProfile("basic");
        service(catalog).apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                ArgumentMatchers.eq("c1"), ArgumentMatchers.eq("tekton"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("tekton", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                                Map.of(), Map.of())))
                        .tektonProfile(true).build());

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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                ComponentRecipe.builder("MANAGEMENT", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1", Map.of(), Map.of())))
                        .platformAlerting(true)
                        .thanosInstall(true).build());

        ComponentInstallService svc = service(catalog, "sd");

        svc.apply(new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "http://gateway:8090/api/alert/webhook", null,
                new ThanosInstallRequest(
                        "monitor", "minio-creds", "minio.default.svc:9000", "thanos", true)), "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        InOrder inOrder = Mockito.inOrder(client);
        inOrder.verify(client).applyThanosObjstore("c1", "monitor", "minio-creds",
                "minio.default.svc:9000", "thanos", true, "monitor", "platform-thanos-objstore");
        inOrder.verify(client).applyComponent(anyString(), anyString(), anyString(), any());
    }

    @Test
    void aMissingThanosParameterIsRejectedBeforeInstalling() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("prometheus-operator", "MANAGEMENT")).thenReturn(
                ComponentRecipe.builder("MANAGEMENT", List.of(
                        new ReleaseSpec(
                                "platform-kps", "monitor", "prometheus-operator", "92.10.1", Map.of(), Map.of())))
                        .platformAlerting(true)
                        .thanosInstall(true).build());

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
                new CalicoInstallRequest("172.16.0.0/16", "GRE")), "admin"))
                .hasMessageContaining("封装方式");
        verify(mapper, never()).insert(any());
    }

    @Test
    void theFormSuppliedCalicoParametersAreUsed() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "calico")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                                Map.of("installation", Map.of("calicoNetwork", Map.of(
                                        "ipPools", List.of(Map.of(
                                                "cidr", "${calico.podCidr}",
                                                "encapsulation", "${calico.encapsulation}"))))),
                                Map.of())))
                        .calicoNetwork(true).build());

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "calico", "INSTALL", null, Map.of(), null, null, null,
                new CalicoInstallRequest("172.16.0.0/16", "IPIP")), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue().get(0).getValues().toString())
                .contains("172.16.0.0/16").contains("IPIP")
                .doesNotContain("10.0.0.0/16");
    }

    private ComponentApplyRequest calicoRequest(String action, Boolean enabled, String resourceVersion) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "calico", action, null, Map.of());
        CalicoInstallRequest config = "INSTALL".equals(action)
                ? new CalicoInstallRequest("172.16.0.0/16", "IPIP") : new CalicoInstallRequest();
        config.setHostEndpointAutoCreate(enabled);
        config.setHostEndpointResourceVersion(resourceVersion);
        req.setCalicoInstall(config);
        return req;
    }

    private void existingCalicoInstallation() {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setValuesSnapshot("""
                {"__platform":{"calicoInstall":{"podCidr":"172.16.0.0/16","encapsulation":"IPIP",
                    "hostEndpointAutoCreate":true,"hostEndpointResourceVersion":"old"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "calico")).thenReturn(op);
    }

    @ParameterizedTest
    @CsvSource({"INSTALL,,", "INSTALL,false,", "INSTALL,true,", "UPGRADE,,", "UPGRADE,false,31", "UPGRADE,true,31"})
    void onlyExplicitHostEndpointChangesReachTheOperator(String action, Boolean enabled, String resourceVersion) {
        if ("UPGRADE".equals(action)) {
            existingCalicoInstallation();
        }
        if (resourceVersion != null) {
            when(client.calicoHostEndpoint("c1")).thenReturn(
                    new CalicoHostEndpointStatusDTO(!enabled, true, null, resourceVersion));
        }
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        service().apply(calicoRequest(action, enabled, resourceVersion), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("calico"), eq(action), releases.capture());
        List<ReleaseInstallSpecDTO> specs = releases.getValue();
        assertThat(specs).extracting(ReleaseInstallSpecDTO::getChartCode)
                .containsExactly("projectcalico-crds", "tigera-operator");
        assertThat(specs.getFirst().getCalicoHostEndpointAutoCreate()).isNull();
        assertThat(specs.getFirst().getCalicoHostEndpointResourceVersion()).isNull();
        ReleaseInstallSpecDTO operator = specs.getLast();
        assertThat(operator.getCalicoHostEndpointAutoCreate()).isEqualTo(enabled);
        assertThat(operator.getCalicoHostEndpointResourceVersion()).isEqualTo(resourceVersion);
        assertThat(operator.getValues().toString()).contains("172.16.0.0/16", "IPIP").doesNotContain("hostEndpoint");
        if (resourceVersion == null) {
            verify(client, never()).calicoHostEndpoint(anyString());
        }
    }

    @Test
    void hostEndpointEditRequiresCurrentEditableConfigurationAndAResourceVersion() {
        existingCalicoInstallation();
        ComponentInstallService svc = service();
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                                Map.of(), Map.of())))
                        .calicoNetwork(true).build());

        ComponentApplyRequest req = new ComponentApplyRequest("c1", "calico", "INSTALL", null, Map.of(),
                null, null, null,
                new CalicoInstallRequest("172.16.0.0/16", "IPIP"));
        req.setImageSource("PLATFORM");
        service(catalog).apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(anyString(), anyString(), anyString(), captor.capture());
        assertThat(captor.getValue()).allSatisfy(s -> assertThat(s.getImageRegistryHost()).isNull());
    }

    @Test
    void aSeaweedfsInstallWithoutStorageClassIsRejectedBeforeHelm() {
        // chart 无条件渲染 storageClassName；空串在 K8s 里是「不用动态供给」，装完是一组永远 Pending 的 PVC，
        // 而 helm 会显示成功 —— 必须在下发前拒
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.49.0",
                                Map.of(), Map.of())))
                        .seaweedStorage(true).build());

        ComponentInstallService svc = service(catalog);

        assertThatThrownBy(() -> svc.apply(new ComponentApplyRequest(
                "c1", "seaweedfs", "INSTALL", null, Map.of()), "admin"))
                .hasMessageContaining("StorageClass");
        verify(mapper, never()).insert(any());
    }

    @Test
    void seaweedRejectsUnavailableStorageBeforeSchedulingTheInstall() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentRecipeCatalog catalog = mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of()).seaweedStorage(true).build());
        Mockito.doThrow(new IllegalStateException("NFS CSI 未安装"))
                .when(storageClasses).requireProvisioning("c1", Set.of("custom"), "配置 SeaweedFS 存储");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(), null, null, null,
                null, null, null, new SeaweedInstallRequest(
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.49.0",
                                Map.of("fullnameOverride", "seaweedfs"), Map.of())))
                        .seaweedStorage(true).build());

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(), null, null, null,
                null, null, null, new SeaweedInstallRequest(
                        "nfs-client", "2Gi", "50Gi", "20Gi", 1, 2, 1, false, null)), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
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
        // 资源限制需要允许表单覆盖，放在固定参数中会在最后一次合并时覆盖用户输入。
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "seaweedfs")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        Map<String, Object> s3Resources = Map.of(
                "requests", Map.of("cpu", "100m", "memory", "256Mi"),
                "limits", Map.of("cpu", "2", "memory", "3Gi"));
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "seaweedfs", "INSTALL", null, Map.of("s3.resources", s3Resources));
        req.setSeaweed(new SeaweedInstallRequest(
                "nfs-client", "2Gi", "50Gi", "20Gi", 1, 1, 1, false, null));

        service().apply(req, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.48.0",
                                Map.of("fullnameOverride", "seaweedfs"), Map.of())))
                        .seaweedStorage(true).build());

        service(catalog).apply(new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(),
                null, null, null, null, null, null,
                new SeaweedInstallRequest(
                        "nfs-client", "1Gi", "10Gi", "1Gi", 1, 1, 1, false, null)), "admin");

        ArgumentCaptor<PlatformComponentOperation> op = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(op.capture());
        // 表单留空 = 集群内地址（release 的 ns + fullnameOverride 决定）；平台的拨号地址不参与
        assertThat(op.getValue().getValuesSnapshot())
                .contains("\"s3Endpoint\":\""
                        + ComponentRecipeCatalog
                                .seaweedS3InClusterEndpoint() + "\"");
    }

    @Test
    void enablingTheSeaweedfsAdminUiCreatesItsSecretAndReferencesIt() {
        // chart 4.46+ 的 admin 绑 0.0.0.0 时没有口令会直接退出 —— 平台先生成凭证 Secret 再引用
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "seaweedfs")).thenReturn(0);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("seaweedfs", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-seaweedfs", "platform-storage", "seaweedfs", "4.48.0",
                                Map.of("fullnameOverride", "seaweedfs"), Map.of())))
                        .seaweedStorage(true).build());

        ComponentInstallService svc = service(catalog);

        svc.apply(new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of(), null, null, null,
                null, null, null, new SeaweedInstallRequest(
                        "nfs-client", "1Gi", "30Gi", "10Gi", 1, 1, 1, true, null)), "admin");

        // 凭证 Secret 必须在 helm 之前就位
        verify(client, timeout(5000)).applySeaweedAdminSecret("c1", "platform-storage",
                "platform-seaweedfs-admin");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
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
        ComponentRecipeCatalog catalog =
                mock(ComponentRecipeCatalog.class);
        when(catalog.recipeOf("calico", "BUSINESS")).thenReturn(
                ComponentRecipe.builder("BUSINESS", List.of(
                        new ReleaseSpec(
                                "platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                                Map.of(), Map.of())))
                        .calicoNetwork(true).build());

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

    /** 扫描后工作线程先写入终态，超时任务不能计为处理成功，管理员也不能收到中止成功的提示。 */
    @Test
    void finishedAfterReadDoesNotCountAsAbandonedOrStale() {
        PlatformComponentOperation pending = new PlatformComponentOperation();
        pending.setId(7L);
        pending.setStatus("RUNNING");
        when(mapper.selectByPrimaryKey(7L)).thenReturn(pending);
        when(mapper.selectStaleRunning(35)).thenReturn(List.of(pending));
        when(mapper.updateById(any())).thenReturn(0);
        ComponentInstallService svc = service();
        assertThatThrownBy(() -> svc.abandon(7L, "admin")).hasMessageContaining("已结束");
        assertThat(svc.markStaleRunning()).isZero();
    }

    @Test
    void listingOperationsAllowsTheFullThirtyMinuteCallBeforeReleasingStaleLocks() {
        PlatformComponentOperation stale = new PlatformComponentOperation();
        stale.setId(7L);
        stale.setStatus("RUNNING");
        when(mapper.selectStaleRunning(35)).thenReturn(List.of(stale));

        service().latestByCluster("c1");

        verify(mapper).updateById(ArgumentMatchers.argThat(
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

    /** 管理集群的无效表单应在平台建桶、发证或插入操作记录前被拒绝。 */
    @ParameterizedTest
    @CsvSource({
            "tempo.monitor.svc, https://es:9200, monitor, 200m, 256Mi, Tempo",
            "tempo:4317, https://, monitor, 200m, 256Mi, ES 地址",
            "tempo:4317, https://es:9200, default, 200m, 256Mi, monitor",
            "tempo:4317, https://es:9200, monitor, 1001m, 256Mi, CPU",
            "tempo:4317, https://es:9200, monitor, 200m, 1025Mi, 内存"
    })
    void rejectsInvalidOtelBeforeProvisioning(String tempo, String es, String namespace, String cpu,
                                              String memory, String error) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig());
        otel.setTempoEndpoint(tempo);
        otel.setLogsEnabled(true);
        otel.setEs(new EsConfig(es, new SecretRef(namespace, "logs"), false));
        otel.setGatewayCpuRequest(cpu);
        otel.setGatewayMemoryRequest(memory);
        // 让旧流程能够正常复用桶和发证，避免存储不可用掩盖 ES 校验过晚的问题。
        ObjectStorageBucketView existing = new ObjectStorageBucketView();
        existing.setId("obk_tempo");
        existing.setBucket("t-25c6a969-tempo");
        when(objectStorage.s3Endpoint("c1")).thenReturn("http://s3:8333");
        when(objectStorage.listBuckets(eq("c1"), any())).thenReturn(List.of(existing));
        when(objectStorage.issueCredential(any(), eq("admin"))).thenReturn(new ObjectCredentialDTO("test", "test"));
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "otel-operator", "INSTALL", null, Map.of());
        request.setOtel(otel);

        assertThatThrownBy(() -> service().apply(request, "admin"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining(error);

        Mockito.verifyNoInteractions(objectStorage);
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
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
                ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("otel-operator"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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

    /** 不论当前功能是否启用，能写入安装快照的地址都不能携带明文认证信息。 */
    @ParameterizedTest
    @CsvSource({
            "harbor, http, http://fixture:marker@proxy:8080",
            "harbor, https, https://proxy?token=marker",
            "harbor, bypass, http://fixture:marker@internal",
            "prometheus-operator, receive, https://fixture:marker@receive/write",
            "prometheus-operator, thanos, fixture:marker@s3:9000",
            "seaweedfs, s3, http://s3:8333?access_key=marker",
            "otel-operator, storage, http://fixture:marker@s3:9000",
            "otel-operator, es, https://es:9200?token=marker",
            "otel-operator, es, https://fixture:marker@es:9200"
    })
    void rejectsCredentialsInSnapshotAddresses(String code, String field, String address) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("cluster");
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(any(), any(), any(), any())).thenReturn(successResult());
        ComponentApplyRequest input = new ComponentApplyRequest("c1", code, "INSTALL", null, Map.of());
        HarborInstallRequest harbor = new HarborInstallRequest("nodePort", "registry.test", 30002, 80);
        switch (field) {
            case "http" -> harbor.setHttpProxy(address);
            case "https" -> harbor.setHttpsProxy(address);
            case "bypass" -> harbor.setNoProxy(address);
            case "receive", "thanos" -> {
                input.setAlertWebhookUrl("https://gateway.example/api/alert/webhook");
                input.setThanosReceiveUrl("receive".equals(field) ? address : "https://receive/write");
                input.setThanosInstall(new ThanosInstallRequest("monitor", "origin",
                        "thanos".equals(field) ? address : "s3:9000", "traces", true));
            }
            case "s3" -> input.setSeaweed(new SeaweedInstallRequest(
                    "nfs", "1Gi", "30Gi", "10Gi", 1, 1, 1, false, address));
            case "storage", "es" -> {
                OtelInstallRequest otel = baseOtel();
                otel.setTempoStorage(new TempoStorageConfig("storage".equals(field) ? address : "s3:9000",
                        "traces", new SecretRef("monitor", "obj"), false, false));
                otel.setEs(new EsConfig("es".equals(field) ? address : "https://es", null, false));
                input.setOtel(otel);
            }
            default -> throw new AssertionError(field);
        }
        if ("harbor".equals(code)) {
            input.setHarbor(harbor);
        }

        assertThatThrownBy(() -> submitAndWait(service(), input))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("地址").hasMessageNotContaining("marker");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
        Mockito.verifyNoInteractions(objectStorage);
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
                ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("otel-operator"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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
                ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("otel-operator"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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
        StorageClassDTO live = new StorageClassDTO();
        live.setName("nfs-csi");
        live.setReclaimPolicy("Retain");
        live.setParameters(Map.of("server", "192.168.31.80", "share", "/data"));
        when(k8s.list(any(StorageClassDTO.class))).thenReturn(List.of(live));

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

        ArgumentCaptor<PlatformComponentOperation> op =
                ArgumentCaptor.forClass(PlatformComponentOperation.class);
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
                ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("otel-operator"),
                ArgumentMatchers.eq("INSTALL"), captor.capture());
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
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
                op -> "SUCCESS".equals(op.getStatus())));
        InOrder inOrder = Mockito.inOrder(client);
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
                ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("otel-operator"),
                ArgumentMatchers.eq("UPGRADE"), captor.capture());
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
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(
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

    private static final ImageRegistry HARBOR_REGISTRY =
            new ImageRegistry("harbor.ackcp.cloud", "platform");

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
        GpuOperatorPreflightDTO p = gpuPreflight();
        p.setReleaseOwnership("PLATFORM");
        p.setOperatorOwnership("PLATFORM");
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"platform-gpu-operator":{"driver":{"enabled":false},"gpuCluster":{"deployCR":true}},
                 "__platform":{"imageSource":"%s"}}
                """.formatted(previous));
        when(mapper.selectLatestSuccess("c1", "gpu-operator")).thenReturn(last);
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "gpu-operator", "UPGRADE", null, Map.of());
        request.setImageSource(requested);

        service().apply(request, "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("gpu-operator"), eq("UPGRADE"), specs.capture());
        assertThat(specs.getValue()).singleElement().extracting(ReleaseInstallSpecDTO::getImageRegistryHost)
                .isEqualTo("PLATFORM".equals(expected) ? HARBOR_REGISTRY.host() : null);
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        tools.jackson.databind.JsonNode snapshot =
                JsonMapper.builder().build().readTree(saved.getValue().getValuesSnapshot());
        assertThat(snapshot.path("__platform").path("imageSource").asString()).isEqualTo(expected);
    }

    /** 普通组件重新发布时尊重上次选择，调用方显式切换时仍校验平台镜像仓库。 */
    @ParameterizedTest
    @CsvSource({"OFFICIAL,,OFFICIAL", "OFFICIAL,PLATFORM,PLATFORM", "PLATFORM,OFFICIAL,OFFICIAL"})
    void ordinaryUpgradeKeepsImageSource(String previous, String requested, String expected) throws Exception {
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"__platform":{"imageSource":"%s"}}
                """.formatted(previous));
        when(mapper.selectLatestSuccess("c1", "metrics-server")).thenReturn(last);
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(imageRegistry.resolve("c1")).thenReturn(HARBOR_REGISTRY);
        when(client.applyComponent(any(), any(), any(), any())).thenReturn(successResult());
        ComponentApplyRequest req = new ComponentApplyRequest("c1", "metrics-server", "UPGRADE", null, Map.of());
        req.setImageSource(requested);

        submitAndWait(service(), req);

        ArgumentCaptor<PlatformComponentOperation> op = ArgumentCaptor.captor();
        verify(mapper).insert(op.capture());
        JsonNode saved = new ObjectMapper().readTree(op.getValue().getValuesSnapshot());
        assertThat(saved.at("/__platform/imageSource").asText()).isEqualTo(expected);
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.captor();
        verify(client).applyComponent(eq("c1"), eq("metrics-server"), eq("UPGRADE"), releases.capture());
        assertThat(releases.getValue()).singleElement().extracting(ReleaseInstallSpecDTO::getImageRegistryHost)
                .isEqualTo("PLATFORM".equals(expected) ? HARBOR_REGISTRY.host() : null);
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
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.forClass(List.class);
        verify(client).applyComponent(eq("c1"), eq("harbor"), any(), releases.capture());
        assertThat(releases.getValue().getFirst().getGatewayListeners())
                .extracting(GatewayListenerDTO::getName).containsExactly("harbor-https");
        // 443 listener 以 merge 方式并进 external-gateway
        verify(client, timeout(3000)).ensureExternalGateway(
                ArgumentMatchers.eq("c1"),
                ArgumentMatchers.eq("istio-system"),
                ArgumentMatchers.eq("external-gateway"),
                ArgumentMatchers.eq("external-gateway"),
                ArgumentMatchers.argThat(list -> list.size() == 1
                        && "harbor-https".equals(list.get(0).getName())
                        && Integer.valueOf(443).equals(list.get(0).getPort())
                        && "harbor.example.com".equals(list.get(0).getHostname())
                        && "harbor-tls".equals(list.get(0).getTlsSecret())),
                ArgumentMatchers.eq(true));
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
        verify(harborRegistry).ensurePlatformPublic("c1", "harbor.example.com", true);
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

        ArgumentCaptor<PlatformComponentOperation> op =
                ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper, timeout(3000)).insert(op.capture());
        String snapshot = op.getValue().getValuesSnapshot();
        assertThat(snapshot).contains("\"https\":true");
        assertThat(snapshot).doesNotContain("BEGIN CERTIFICATE").doesNotContain("PRIVATE KEY");
    }

    /** 端口变更不能覆盖独立的 HTTPS 代理，清空代理要同时移除历史 Chart 参数。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void harborProxyFollowsExplicitClearOrOmission(boolean clear) throws Exception {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(client.applyComponent(any(), any(), any(), any())).thenReturn(successResult());
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"__platform":{"harbor":{"host":"repo.example","httpProxy":"http://proxy-a:80",
                  "httpsProxy":"http://proxy-b:80","noProxy":".svc"}},
                 "platform-harbor":{"proxy":{"httpProxy":"http://proxy-a:80","httpsProxy":"http://proxy-b:80",
                  "noProxy":".svc","components":["core"]}}}
                """);
        when(mapper.selectLatestSuccess("c1", "harbor")).thenReturn(last);
        HarborInstallRequest edit = new HarborInstallRequest("nodePort", "repo.example", 30008, 80);
        if (clear) {
            edit.setHttpProxy("");
            edit.setHttpsProxy("");
        }
        ComponentApplyRequest request = harborRequest(edit);
        request.setAction("UPGRADE");
        submitAndWait(service(), request);

        ArgumentCaptor<PlatformComponentOperation> op = ArgumentCaptor.captor();
        verify(mapper).insert(op.capture());
        ObjectMapper json = new ObjectMapper();
        JsonNode saved = json.readTree(op.getValue().getValuesSnapshot());
        JsonNode proxy = saved.at("/platform-harbor/proxy");
        assertThat(proxy.at("/components/0").asText()).isEqualTo("core");
        assertThat(proxy.path("httpProxy").asText("")).isEqualTo(clear ? "" : "http://proxy-a:80");
        assertThat(proxy.path("httpsProxy").asText("")).isEqualTo(clear ? "" : "http://proxy-b:80");
        assertThat(proxy.path("noProxy").asText("")).isEqualTo(clear ? "" : ".svc");
        assertThat(saved.at("/__platform/harbor/httpsProxy").asText("")).isEqualTo(clear ? "" : "http://proxy-b:80");
        assertThat(saved.at("/__platform/harbor/noProxy").asText("")).isEqualTo(clear ? "" : ".svc");
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.captor();
        verify(client).applyComponent(eq("c1"), eq("harbor"), eq("UPGRADE"), releases.capture());
        assertThat(json.valueToTree(releases.getValue().getFirst().getValues()).path("proxy")).isEqualTo(proxy);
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
        ComponentStatusDTO row = new ComponentStatusDTO();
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
        verify(harborRegistry).ensurePlatformPublic("c1", "10.0.0.5:30002", false);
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

        verify(mapper, timeout(3000)).updateById(ArgumentMatchers.argThat(o ->
                "SUCCESS".equals(o.getStatus())
                        && o.getMessage() != null
                        && o.getMessage().contains("镜像项目/凭据同步失败")
                        && !o.getMessage().contains("harbor unreachable")));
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
        ObjectMapper json = new ObjectMapper();
        JsonNode values = json.valueToTree(specs.getValue().getFirst().getValues());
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
        verify(mapper, Mockito.times(2)).insert(operation.capture());
        last.setValuesSnapshot(operation.getValue().getValuesSnapshot());
        JsonNode snapshot = json.readTree(last.getValuesSnapshot());
        assertThat(snapshot.at("/__platform/harbor/migrationPaused").asBoolean()).isTrue();
        assertThat(snapshot.at("/platform-harbor/core/replicas").asInt()).isEqualTo(2);
        verify(harborRegistry, never()).refreshGcSchedule(anyString(), anyString(), ArgumentMatchers.anyBoolean());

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
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setToVersion("1.19.4");
        last.setValuesSnapshot("{}");
        when(mapper.selectLatestSuccess("c1", "harbor")).thenReturn(last);
        when(harborRegistry.ensureAll("c1", "10.0.0.5:30002", false, false))
                .thenThrow(new IllegalStateException("tenant sync"));
        when(harborRegistry.refreshGcSchedule("c1", "10.0.0.5:30002", false))
                .thenThrow(new IllegalStateException("secret response"));
        ComponentApplyRequest req = harborRequest(new HarborInstallRequest("10.0.0.5"));
        req.setAction("UPGRADE");
        service().apply(req, "admin");
        verify(mapper, timeout(3000)).updateById(ArgumentMatchers.argThat(o ->
                "SUCCESS".equals(o.getStatus()) && o.getMessage().contains("GC 定时任务刷新失败")
                        && o.getMessage().contains("镜像项目/凭据同步失败")
                        && !o.getMessage().contains("tenant sync") && !o.getMessage().contains("secret response")));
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

    private static ComponentInstallResultDTO successResult() {
        ComponentInstallResultDTO r = new ComponentInstallResultDTO();
        r.setSuccess(true);
        ReleaseStatusDTO s = new ReleaseStatusDTO();
        s.setReleaseName("platform-metrics-server");
        s.setStatus("SUCCESS");
        r.setReleases(List.of(s));
        return r;
    }

    private static ComponentInstallResultDTO failureResult() {
        ComponentInstallResultDTO r = successResult();
        r.setSuccess(false);
        r.setMessage("预检失败：values path not found");
        r.getReleases().get(0).setStatus("FAILED");
        return r;
    }

    // ---------- Tempo 存储来源：平台对象存储（默认）/ 外部地址 ----------

    /** 平台桶属于默认租户，真实全名由租户短码与逻辑名组成。 */
    private void prepareTempoBucket() {
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("tenant-a");
        tenant.setName("default");
        when(tenantService.list()).thenReturn(List.of(tenant));
        ObjectStorageBucketView bucket = new ObjectStorageBucketView();
        bucket.setId("obk_tempo");
        bucket.setTenantId("tenant-a");
        bucket.setClusterId("c1");
        bucket.setBucket("t-b21d6bfe-tempo");
        bucket.setStatus("ACTIVE");
        when(objectStorage.s3Endpoint("c1")).thenReturn("http://seaweedfs-s3.platform-storage:8333");
        when(objectStorage.listBuckets("c1", "tenant-a")).thenReturn(List.of(bucket));
        when(objectStorage.issueCredential(any(), anyString()))
                .thenReturn(new ObjectCredentialDTO("AK-TEMPO", "SK-TEMPO"));
    }

    /** 版本、入库或启动授权失败时不能提前发证，复用的存储桶也不能被回收。 */
    @ParameterizedTest
    @ValueSource(strings = {"version", "insert", "permission"})
    void rejectedTempoAttemptDoesNotIssueCredentials(String stage) throws Exception {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        prepareTempoBucket();
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "otel-operator", "INSTALL",
                "version".equals(stage) ? "invalid-version" : null, Map.of());
        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig());
        request.setOtel(otel);
        if ("permission".equals(stage)) {
            doThrow(new ComponentAuthorization.Denied("权限已收回")).when(authorization).checkBearer(any(), eq(false));
            submitAndWait(service(), request);
            completedOperation("CANCELED");
        } else if ("insert".equals(stage)) {
            doThrow(new IllegalStateException("write failed")).when(mapper).insert(any());
            assertThatThrownBy(() -> service().apply(request, "admin")).hasMessage("write failed");
        } else {
            assertThatThrownBy(() -> service().apply(request, "admin")).hasMessageContaining("目标版本");
            verify(objectStorage, never()).listBuckets(any(), any());
        }
        verify(objectStorage, never()).issueCredential(any(), any());
        verify(objectStorage, never()).deleteBucket(any(), any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    @Test
    void tempoStorageDefaultsToPlatformObjectStorage() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        prepareTempoBucket();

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
                .containsEntry("bucket", "t-b21d6bfe-tempo")
                .containsEntry("insecure", true);

        // 凭据是本次刚发放的：直接下发，不去读来源 Secret；桶已存在就不再建
        verify(client).applyTempoObjstore("c1", null, null, "monitor", "platform-tempo-objstore",
                "AK-TEMPO", "SK-TEMPO");
        verify(objectStorage, never()).createBucket(any(), anyString());
    }

    @Test
    void tempoPlatformStorageSnapshotKeepsSourceAndTheLogicalBucket() throws Exception {
        // 表单只保存逻辑名和归属，Helm 独立使用实际桶名。
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(mapper.countRunning("c1", "otel-operator")).thenReturn(0);
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());

        prepareTempoBucket();

        OtelInstallRequest otel = baseOtel();
        otel.setTempoStorage(new TempoStorageConfig());
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "INSTALL", null, Map.of());
        req.setOtel(otel);

        service().apply(req, "admin");

        ArgumentCaptor<PlatformComponentOperation> captor =
                ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(captor.capture());
        JsonNode snapshot = new ObjectMapper().readTree(captor.getValue().getValuesSnapshot());
        JsonNode saved = snapshot.at("/__platform/otel/tempoStorage");
        assertThat(saved.path("source").asText()).isEqualTo("PLATFORM");
        assertThat(saved.path("bucketName").asText()).isEqualTo("tempo");
        assertThat(saved.path("bucketId").asText()).isEqualTo("obk_tempo");
        assertThat(saved.path("tenantId").asText()).isEqualTo("tenant-a");
        assertThat(saved.has("bucket")).isFalse();
        assertThat(snapshot.at("/platform-tempo/tempo/storage/trace/s3/bucket").asText()).isEqualTo("t-b21d6bfe-tempo");
        assertThat(snapshot.toString()).doesNotContain("AK-TEMPO", "SK-TEMPO");
    }

    @Test
    void migratedSnapshotReusesBoundBucketWithoutAddingAnotherPrefix() {
        // 测试库按安装当时的桶台账补齐绑定，升级只按已保存的归属与 ID 发证。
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
                + "\"source\":\"PLATFORM\",\"bucketName\":\"tempo\",\"tenantId\":\"tenant-a\",\"bucketId\":\"obk_tempo\","
                + "\"credentialSecret\":{\"namespace\":\"monitor\",\"name\":\"platform-tempo-objstore\"},"
                + "\"insecureSkipVerify\":true,\"plaintext\":true},"
                + "\"es\":{\"endpoint\":\"https://es:9200\"}}}}");
        when(mapper.selectLatestSuccess("c1", "otel-operator")).thenReturn(prev);

        prepareTempoBucket();

        // 没改动的编辑：表单不会下发 otel，后端只用上次成功的快照
        ComponentApplyRequest req = new ComponentApplyRequest(
                "c1", "otel-operator", "EDIT", null, Map.of());

        service().apply(req, "admin");

        verify(objectStorage, never()).createBucket(any(), anyString());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client, timeout(5000)).applyComponent(
                eq("c1"), eq("otel-operator"), eq("EDIT"), captor.capture());
        ReleaseInstallSpecDTO tempo = captor.getValue().stream()
                .filter(spec -> "platform-tempo".equals(spec.getReleaseName())).findFirst().orElseThrow();
        assertThat(tempo.getValues().toString()).contains("t-b21d6bfe-tempo")
                .doesNotContain("t-b21d6bfe-t-b21d6bfe-tempo");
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
        storage.setBucketName("tempo");
        storage.setPlaintext(false);
        otel.setTempoStorage(storage);
        req.setOtel(otel);

        Assertions.assertThatThrownBy(() -> service().apply(req, "admin"))
                .hasMessageContaining("凭证 Secret");
    }

    /** Harbor 出网代理：给了代理就补一份 noProxy（集群内 + 内网），否则 Harbor 连自己的 DB 也走代理 */
    @Test
    void harborProxyValuesDefaultNoProxyToClusterAndIntranet() {
        HarborInstallRequest req = new HarborInstallRequest();
        req.setHost("harbor.ackcp.cloud");
        req.setHttpProxy(" http://192.168.31.239:7890 ");
        req.setHttpsProxy("http://192.168.31.239:7890");

        Map<String, Object> proxy = HarborValues.harborProxyValues(req);

        assertThat(proxy).containsEntry("httpProxy", "http://192.168.31.239:7890")
                .containsEntry("httpsProxy", "http://192.168.31.239:7890");
        assertThat((String) proxy.get("noProxy"))
                .contains("harbor.ackcp.cloud").contains(".cluster.local").contains("192.168.0.0/16");

        req.setNoProxy("127.0.0.1,localhost");
        assertThat(HarborValues.harborProxyValues(req))
                .containsEntry("noProxy", "127.0.0.1,localhost");

        assertThat(HarborValues.harborProxyValues(new HarborInstallRequest())).isEmpty();
    }

    /** 走 istio（route）时不该再带 NodePort 段：三种暴露方式只写选中的那一段 */
    @Test
    void harborExposeValuesOnlyEmitTheSelectedMode() {
        HarborInstallRequest route = new HarborInstallRequest();
        route.setExposeMode("route");
        route.setHost("harbor.ackcp.cloud");
        route.setHttps(true);

        Map<String, Object> expose = HarborValues.harborExposeValues(route);

        assertThat(expose).containsKeys("type", "tls", "route")
                .doesNotContainKeys("nodePort", "loadBalancer");
        @SuppressWarnings("unchecked")
        Map<String, Object> tls = (Map<String, Object>) expose.get("tls");
        assertThat(tls).containsEntry("enabled", false);   // TLS 在网关终止，Harbor 自己仍是 HTTP
        @SuppressWarnings("unchecked")
        Map<String, Object> viaRoute = (Map<String, Object>) expose.get("route");
        assertThat(viaRoute.toString()).contains("sectionName=harbor-https");

        Map<String, Object> nodePort =
                HarborValues.harborExposeValues(new HarborInstallRequest("nodePort", "10.0.0.5", 30002, 80));
        assertThat(nodePort).containsKeys("type", "nodePort").doesNotContainKeys("route", "loadBalancer");
    }

    /** 表单留空 = 用配置：域名取 default-host，证书取 tls-cert-file/tls-key-file */
    @Test
    void harborDefaultsFillHostAndCertificateFromConfig(@TempDir Path dir) throws Exception {
        Path cert = dir.resolve("harbor.pem");
        Path key = dir.resolve("harbor.key");
        Files.writeString(cert, "CERT-PEM");
        Files.writeString(key, "KEY-PEM");

        HarborInstallHandler svc = harborHandler(cert.toString(), key.toString());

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
    void missingCertificateFileReportsTypeWithoutPath(@TempDir Path dir) {
        HarborInstallHandler svc = harborHandler(dir.resolve("nope.pem").toString(), "");

        HarborInstallRequest out = new HarborInstallRequest();
        out.setExposeMode("route");
        out.setHttps(true);

        assertThatThrownBy(() -> svc.applyHarborDefaults(out))
                .hasMessageContaining("Harbor 证书").hasMessageNotContaining("nope.pem");
    }

    /** 未指定操作时按安装处理。数据库生成的主键必须传给同一个异步任务。 */
    @Test
    void pendingInsertPrecedesRunningAndDispatchForTheSameOperation() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "metrics-server", null, null, Map.of());

        Long id = service().apply(request, "operator");

        assertThat(id).isEqualTo(1L);
        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())));
        InOrder order = Mockito.inOrder(mapper, client);
        order.verify(mapper).insert(ArgumentMatchers.argThat(op -> "PENDING".equals(op.getStatus())
                && "INSTALL".equals(op.getAction()) && "operator".equals(op.getOperator())));
        order.verify(mapper).updateById(ArgumentMatchers.argThat(op ->
                id.equals(op.getId()) && "RUNNING".equals(op.getStatus())));
        order.verify(client).applyComponent(eq("c1"), eq("metrics-server"), eq("INSTALL"), any());
        order.verify(mapper).updateById(ArgumentMatchers.argThat(op ->
                id.equals(op.getId()) && "SUCCESS".equals(op.getStatus())));
    }

    /** 新卷的存储类不可用时，必须在 Tempo 申请存储桶及凭据之前退出。 */
    @Test
    void rejectedTempoStorageClassPreventsObjectStorageProvisioning() {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "otel-operator", "INSTALL", null,
                Map.of("persistence.storageClassName", "unavailable"));
        request.setOtel(baseOtel());
        IllegalStateException denied = new IllegalStateException("存储类不可用");
        doThrow(denied).when(storageClasses).requireProvisioning("c1", Set.of("unavailable"), "配置组件存储");

        assertThatThrownBy(() -> service().apply(request, "admin")).isSameAs(denied);

        Mockito.verifyNoInteractions(objectStorage);
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(anyString(), anyString(), anyString(), any());
    }

    /** 只有失败记录时允许从中恢复普通表单值，但不能把失败尝试中的 HTTPS 配置视为已生效。 */
    @Test
    void failedIstioAttemptCannotEnableHttpsOnRetry() throws Exception {
        ComponentApplyRequest request = istioRequest(null);
        PlatformComponentOperation failed = new PlatformComponentOperation();
        failed.setStatus("FAILED");
        failed.setValuesSnapshot("""
                {"__platform":{"istioHttps":{"hostname":"failed.example.com","secretName":"failed-tls"}}}
                """);
        when(mapper.selectLatestAttempt("c1", "istio")).thenReturn(failed);

        service().apply(request, "admin");

        verify(mapper, timeout(5000)).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())));
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        JsonNode snapshot = new ObjectMapper().readTree(saved.getValue().getValuesSnapshot());
        assertThat(snapshot.at("/__platform/istioHttps").isMissingNode()).isTrue();
        verify(client, never()).ensureExternalGateway(any(), any(), any(), any(), any(), any(), any());
        verify(client, never()).applyIstioHttps(any(), any(), any(), any());
    }

    /** 成功卸载后重新安装时可以选择新磁盘，镜像来源仍能从最近一次失败尝试中恢复。 */
    @Test
    void longhornReinstallAfterUninstallUsesAttemptOnlyForFormDefaults() throws Exception {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        PlatformComponentOperation removed = new PlatformComponentOperation();
        removed.setAction("UNINSTALL");
        removed.setValuesSnapshot("""
                {"platform-longhorn":{"confirmRelease":"platform-longhorn"}}
                """);
        when(mapper.selectLatestSuccess("c1", "longhorn")).thenReturn(removed);
        PlatformComponentOperation failed = new PlatformComponentOperation();
        failed.setAction("INSTALL");
        failed.setStatus("FAILED");
        failed.setValuesSnapshot("""
                {"platform-longhorn":{"platformLonghorn":{"nodes":["old"],"diskPath":"/mnt/old",
                  "replicas":1,"reservedPercentage":10}},"__platform":{"imageSource":"OFFICIAL"}}
                """);
        when(mapper.selectLatestAttempt("c1", "longhorn")).thenReturn(failed);
        Map<String, Object> plan = Map.of("nodes", List.of("new"), "diskPath", "/mnt/new",
                "replicas", 1, "reservedPercentage", 10);
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "longhorn", "INSTALL", null,
                Map.of("longhorn", plan));

        service().apply(request, "admin");

        verify(client, timeout(5000)).applyComponent(eq("c1"), eq("longhorn"), eq("INSTALL"), any());
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        JsonNode snapshot = new ObjectMapper().readTree(saved.getValue().getValuesSnapshot());
        assertThat(snapshot.at("/platform-longhorn/platformLonghorn/diskPath").asText()).isEqualTo("/mnt/new");
        assertThat(snapshot.at("/__platform/imageSource").asText()).isEqualTo("OFFICIAL");
        verify(imageRegistry, never()).resolve("c1");
    }

    /** 每个用例独占一个服务实例。等待工作线程退出后再检查终态，避免提前断言后续调用没有发生。 */
    private void submitAndWait(ComponentInstallService service, ComponentApplyRequest request)
            throws InterruptedException {
        ExecutorService executor = (ExecutorService) ReflectionTestUtils.getField(service, "executor");
        assertThat(executor).isNotNull();
        try {
            assertThat(service.apply(request, "admin")).isEqualTo(1L);
        } finally {
            executor.shutdown();
        }
        assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).as("组件操作应在超时前结束").isTrue();
    }

    /** 同一操作先写 RUNNING，再写一次终态。刷新等后置步骤不能覆盖已经保存的结果。 */
    private PlatformComponentOperation completedOperation(String status) {
        ArgumentCaptor<PlatformComponentOperation> updates = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper, Mockito.times(2)).updateById(updates.capture());
        assertThat(updates.getAllValues()).extracting(PlatformComponentOperation::getId).containsExactly(1L, 1L);
        assertThat(updates.getAllValues()).extracting(PlatformComponentOperation::getStatus)
                .containsExactly("RUNNING", status);
        PlatformComponentOperation done = updates.getValue();
        assertThat(done.getFinishedAt()).isNotNull();
        return done;
    }

    private ComponentApplyRequest seaweedRequest(boolean adminEnabled) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "seaweedfs", "INSTALL", null, Map.of());
        request.setSeaweed(new SeaweedInstallRequest(
                "nfs-client", "1Gi", "30Gi", "10Gi", 1, 1, 1, adminEnabled, null));
        return request;
    }

    /** 凭据已写入后撤权，必须在提交 release 前停止，取消记录只能描述 Helm 未执行。 */
    @Test
    void revocationAfterSecretsCancelsBeforeDispatch() throws InterruptedException {
        Mockito.doNothing().doThrow(new ComponentAuthorization.Denied("权限已收回"))
                .when(authorization).checkBearer(any(), eq(false));

        submitAndWait(service(), seaweedRequest(true));

        PlatformComponentOperation done = completedOperation("CANCELED");
        assertThat(done.getMessage()).contains("权限已收回");
        assertThat(done.getLogTail()).isEqualTo("platform-seaweedfs：未执行");
        InOrder order = Mockito.inOrder(authorization, client);
        order.verify(authorization).checkBearer(any(), eq(false));
        order.verify(client).applySeaweedAdminSecret("c1", "platform-storage", "platform-seaweedfs-admin");
        order.verify(client).ensureSeaweedS3Config("c1");
        order.verify(authorization).checkBearer(any(), eq(false));
        verify(client, never()).applyComponent(any(), any(), any(), any());
        verify(components, never()).refresh(any());
    }

    /** 管理台关闭时仍需在下发前准备 S3 身份。 */
    @Test
    void seaweedWithoutAdminStillPreparesS3BeforeDispatch() throws InterruptedException {
        when(client.applyComponent(eq("c1"), eq("seaweedfs"), eq("INSTALL"), any())).thenReturn(successResult());

        submitAndWait(service(), seaweedRequest(false));

        completedOperation("SUCCESS");
        verify(client, never()).applySeaweedAdminSecret(any(), any(), any());
        InOrder order = Mockito.inOrder(client, authorization);
        order.verify(authorization).checkBearer(any(), eq(false));
        order.verify(client).ensureSeaweedS3Config("c1");
        order.verify(authorization).checkBearer(any(), eq(false));
        order.verify(client).applyComponent(eq("c1"), eq("seaweedfs"), eq("INSTALL"), any());
    }

    /** Longhorn 操作的两次校验都必须要求平台管理员身份。 */
    @Test
    void longhornRequiresAdminAtBothChecks() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        Map<String, Object> plan = Map.of("nodes", List.of("node1"), "diskPath", "/mnt/longhorn",
                "replicas", 1, "reservedPercentage", 10);
        when(client.applyComponent(eq("c1"), eq("longhorn"), eq("INSTALL"), any())).thenReturn(successResult());

        submitAndWait(service(), new ComponentApplyRequest("c1", "longhorn", "INSTALL", null,
                Map.of("longhorn", plan)));

        completedOperation("SUCCESS");
        InOrder order = Mockito.inOrder(authorization, client);
        order.verify(authorization, Mockito.times(2)).checkBearer(any(), eq(true));
        order.verify(client).applyComponent(eq("c1"), eq("longhorn"), eq("INSTALL"), any());
        verify(authorization, never()).checkBearer(any(), eq(false));
    }

    /** Secret 写入失败后不能继续准备其他资源，也不能提交组件操作。 */
    @Test
    void secretFailureStopsBeforeRemainingSecretsAndDispatch() throws InterruptedException {
        doThrow(new CloudPlatformException(5000, "管理台凭据写入失败")).when(client)
                .applySeaweedAdminSecret("c1", "platform-storage", "platform-seaweedfs-admin");

        submitAndWait(service(), seaweedRequest(true));

        PlatformComponentOperation done = completedOperation("FAILED");
        assertThat(done.getMessage()).contains("管理台凭据写入失败");
        assertThat(done.getLogTail()).isNull();
        verify(authorization).checkBearer(any(), eq(false));
        verify(client, never()).ensureSeaweedS3Config(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
        verify(clusterService, never()).refreshCapabilityQuietly(any());
    }

    /** 未插入有效的待执行记录时，不能提交没有可追踪 ID 的任务。 */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void missingOperationIdStopsBeforeDispatch(int inserted) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        Mockito.doReturn(inserted).when(mapper).insert(any());
        ComponentInstallService svc = service();
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of());
        assertThatThrownBy(() -> svc.apply(request, "admin")).hasMessageContaining("操作记录");
        verify(mapper, never()).updateById(any());
        Mockito.verifyNoInteractions(authorization, client);
    }

    /** 抢占失败时，任务已由其他写入方结束，不能下发或覆盖终态。 */
    @Test
    void noDispatchWhenPendingOperationHasAlreadyEnded() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.updateById(any())).thenReturn(0);
        submitAndWait(service(), new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()));
        verify(mapper).updateById(ArgumentMatchers.argThat(op -> "RUNNING".equals(op.getStatus())));
        Mockito.verifyNoInteractions(authorization, client);
    }

    /** 启动写入失败后仍尝试释放本次操作的并发锁，不能执行安装。 */
    @Test
    void failedRunningUpdateClosesWithoutDispatch() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(mapper.updateById(any())).thenThrow(new IllegalStateException("db-sensitive")).thenReturn(1);
        submitAndWait(service(), new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()));
        PlatformComponentOperation done = completedOperation("FAILED");
        assertThat(done.getMessage()).doesNotContain("db-sensitive");
        Mockito.verifyNoInteractions(authorization, client);
    }

    /** 已经成功的安装只允许重试保存，不能改写成执行失败或再次下发。 */
    @Test
    void successfulInstallRetriesOnlyTheResultWrite() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(mapper.updateById(any())).thenReturn(1).thenThrow(new IllegalStateException("db")).thenReturn(1);
        submitAndWait(service(), new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()));
        ArgumentCaptor<PlatformComponentOperation> writes = ArgumentCaptor.captor();
        verify(mapper, Mockito.times(3)).updateById(writes.capture());
        assertThat(writes.getAllValues()).extracting(PlatformComponentOperation::getStatus)
                .containsExactly("RUNNING", "SUCCESS", "SUCCESS");
        verify(client).applyComponent(anyString(), anyString(), anyString(), any());
        verify(components).refresh("c1");
        verify(clusterService).refreshCapabilityQuietly("c1");
    }

    /** 更新响应丢失后重试影响零行，回读确认成功才能触发刷新，不得覆盖管理员先写入的终态。 */
    @ParameterizedTest
    @CsvSource({"SUCCESS,1", "CANCELED,0", "UNKNOWN,0"})
    void lostCommitResponseRefreshesOnlyConfirmedSuccess(String status, int refreshes) throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(mapper.updateById(any())).thenReturn(1).thenThrow(new IllegalStateException("lost reply")).thenReturn(0);
        PlatformComponentOperation stored = new PlatformComponentOperation();
        stored.setStatus(status);
        when(mapper.selectByPrimaryKey(1L)).thenReturn(stored);
        submitAndWait(service(), new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()));
        verify(client).applyComponent(anyString(), anyString(), anyString(), any());
        verify(mapper).selectByPrimaryKey(1L);
        verify(components, Mockito.times(refreshes)).refresh("c1");
        verify(clusterService, Mockito.times(refreshes)).refreshCapabilityQuietly("c1");
        verify(mapper, never()).updateById(ArgumentMatchers.argThat(row -> "FAILED".equals(row.getStatus())));
    }

    /** 连续两次无法确认结果时，保留可核对状态，不能把成功误报成执行失败。 */
    @Test
    void unavailableResultStorageDoesNotMarkSuccessfulExecutionFailed() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        when(mapper.updateById(any())).thenReturn(1).thenThrow(new IllegalStateException("db-sensitive"))
                .thenThrow(new IllegalStateException("db-sensitive")).thenReturn(1);
        submitAndWait(service(), new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()));
        ArgumentCaptor<PlatformComponentOperation> writes = ArgumentCaptor.captor();
        verify(mapper, Mockito.times(4)).updateById(writes.capture());
        assertThat(writes.getAllValues()).extracting(PlatformComponentOperation::getStatus)
                .containsExactly("RUNNING", "SUCCESS", "SUCCESS", "UNKNOWN");
        assertThat(writes.getValue().getMessage()).contains("成功").doesNotContain("db-sensitive");
        verify(client).applyComponent(anyString(), anyString(), anyString(), any());
    }

    /** 超时扫描、手动中止读到的旧快照都不能算作写入成功。 */
    @Test
    void lostRaceDoesNotCountStaleRowsOrAcknowledgeAbandon() {
        PlatformComponentOperation row = new PlatformComponentOperation();
        row.setId(16L);
        row.setStatus("RUNNING");
        when(mapper.selectStaleRunning(35)).thenReturn(List.of(row));
        when(mapper.selectByPrimaryKey(16L)).thenReturn(row);
        when(mapper.updateById(any())).thenReturn(0);
        ComponentInstallService service = service();
        assertThat(service.markStaleRunning()).isZero();
        assertThatThrownBy(() -> service.abandon(16L, "admin")).hasMessageContaining("已结束");
    }

    /** 执行结果同时出现失败和跳过时保留失败，不能执行告警联动或刷新。 */
    @Test
    void failedReleaseTakesPrecedenceOverSkippedAndSuppressesFollowUps() throws InterruptedException {
        ComponentInstallService service = alertingService();
        ComponentInstallResultDTO result = failureResult();
        result.getReleases().getFirst().setReleaseName("platform-kps");
        result.getReleases().getFirst().setMessage("x".repeat(8200));
        ReleaseStatusDTO skipped = new ReleaseStatusDTO();
        skipped.setReleaseName("next");
        skipped.setStatus("SKIPPED");
        result.setReleases(List.of(result.getReleases().getFirst(), skipped));
        result.setMessage("失败原因" + "a".repeat(1000));
        when(client.applyComponent(eq("c1"), eq("prometheus-operator"), eq("INSTALL"), any())).thenReturn(result);

        submitAndWait(service, new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null,
                Map.of(), "http://gateway:8090/api/alert/webhook"));

        PlatformComponentOperation done = completedOperation("FAILED");
        assertThat(done.getMessage()).hasSize(1000).startsWith("失败原因");
        assertThat(done.getLogTail()).hasSize(8192).endsWith("\nnext：未执行");
        verify(client, never()).applyPlatformAlerting(any(), any(), any(), any());
        verify(components, never()).refresh(any());
        verify(clusterService, never()).refreshCapabilityQuietly(any());
    }

    /** 路由模式升级仍需下发 443 监听器，是否暂停迁移只影响依赖 Harbor Core 的操作。 */
    private ComponentApplyRequest harborRouteUpgrade(boolean paused) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(components.status("c1")).thenReturn(List.of(healthy("istio")));
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("{}");
        when(mapper.selectLatestSuccess("c1", "harbor")).thenReturn(last);
        ComponentInstallResultDTO result = successResult();
        result.setMessage("升级完成");
        result.getReleases().getFirst().setReleaseName("platform-harbor");
        when(client.applyComponent(eq("c1"), eq("harbor"), eq("UPGRADE"), any())).thenReturn(result);
        HarborInstallRequest form = new HarborInstallRequest("route", "harbor.example.com", 30002, 80);
        form.setHttps(true);
        form.setMigrationPaused(paused);
        ComponentApplyRequest request = harborRequest(form);
        request.setAction("UPGRADE");
        return request;
    }

    @Test
    void pausedHarborStillMergesHttpsListenerWithoutContactingCore() throws InterruptedException {
        when(client.ensureExternalGateway(eq("c1"), eq("istio-system"), eq("external-gateway"),
                eq("external-gateway"), any(), eq(true))).thenReturn(false);

        submitAndWait(service(), harborRouteUpgrade(true));

        PlatformComponentOperation done = completedOperation("SUCCESS");
        assertThat(done.getMessage()).contains("443 listener 未下发");
        InOrder order = Mockito.inOrder(client);
        order.verify(client).applyHarborSecrets("c1", "harbor", "platform-harbor-secrets");
        order.verify(client).applyComponent(eq("c1"), eq("harbor"), eq("UPGRADE"), any());
        order.verify(client).ensureExternalGateway(eq("c1"), eq("istio-system"), eq("external-gateway"),
                eq("external-gateway"), any(), eq(true));
        Mockito.verifyNoInteractions(harborRegistry);
    }

    /** Harbor 退出网关 HTTPS 模式后，升级完成再请求清理原监听，不影响仓库凭据。 */
    @ParameterizedTest
    @ValueSource(strings = {"route", "nodePort", "loadBalancer"})
    void leavingHarborHttpsRouteClearsOnlyItsListener(String mode) throws InterruptedException {
        ComponentApplyRequest request = harborRouteUpgrade(false);
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"__platform":{"harbor":{"exposeMode":"route","https":true,"host":"harbor.example.com"}}}
                """);
        when(mapper.selectLatestSuccess("c1", "harbor")).thenReturn(last);
        request.getHarbor().setExposeMode(mode);
        request.getHarbor().setHttps(false);
        submitAndWait(service(), request);
        completedOperation("SUCCESS");
        InOrder order = Mockito.inOrder(client);
        order.verify(client).applyComponent(eq("c1"), eq("harbor"), eq("UPGRADE"), any());
        order.verify(client).clearExternalGatewayListeners("c1", "harbor");
    }

    /** 已切换到直连的操作仍能重试清理。上次清理失败时成功快照可能已不包含原路由。 */
    @Test
    void harborCleanupRetryIsSafeAndDoesNotExposeRawErrors() throws InterruptedException {
        ComponentApplyRequest request = harborRouteUpgrade(false);
        request.getHarbor().setExposeMode("nodePort");
        request.getHarbor().setHttps(false);
        when(client.clearExternalGatewayListeners("c1", "harbor")).thenThrow(new IllegalStateException(KEY_PEM));
        submitAndWait(service(), request);
        assertThat(completedOperation("SUCCESS").getMessage()).contains("旧监听未清理").doesNotContain("PRIVATE KEY");
    }

    /** 四处联动故障独立处理。网关提示排在 GC 和租户提示之前，公开读和 GC 的原始异常不进入消息。 */
    @Test
    void harborWarningsKeepTheirOrderAndDoNotLeakGcOrPublicProjectErrors() throws InterruptedException {
        when(client.ensureExternalGateway(eq("c1"), eq("istio-system"), eq("external-gateway"),
                eq("external-gateway"), any(), eq(true))).thenThrow(new IllegalStateException("网关写入失败 raw-upstream"));
        doThrow(new IllegalStateException("公开读失败")).when(harborRegistry).ensurePlatformPublic("c1", "harbor.example.com", true);
        when(harborRegistry.ensureAll("c1", "harbor.example.com", true, false))
                .thenThrow(new IllegalStateException("租户不可用"));
        when(harborRegistry.refreshGcSchedule("c1", "harbor.example.com", true))
                .thenThrow(new IllegalStateException("GC 原始响应"));

        submitAndWait(service(), harborRouteUpgrade(false));

        PlatformComponentOperation done = completedOperation("SUCCESS");
        assertThat(done.getMessage()).contains("未能设置公共项目匿名拉取")
                .containsSubsequence("升级完成", "网关写入失败", "GC 定时任务刷新失败", "镜像项目/凭据同步失败")
                .doesNotContain("租户不可用")
                .doesNotContain("GC 原始响应", "公开读失败", "raw-upstream");
        InOrder order = Mockito.inOrder(harborRegistry);
        order.verify(harborRegistry).ensurePlatformPublic("c1", "harbor.example.com", true);
        order.verify(harborRegistry).ensureAll("c1", "harbor.example.com", true, false);
        order.verify(harborRegistry).refreshGcSchedule("c1", "harbor.example.com", true);
    }

    /** 直连 Harbor 的证书、管理口令和外部连接凭据必须依次就绪，首次安装强制同步租户。 */
    @Test
    void harborDirectTlsAndExternalCredentialsPrecedeDispatchAndStayOutOfHistory() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(client.applyComponent(eq("c1"), eq("harbor"), eq("INSTALL"), any())).thenReturn(successResult());
        HarborInstallRequest form = new HarborInstallRequest("nodePort", "harbor.example.com", 30002, 80);
        form.setHttps(true);
        form.setHttpsNodePort(30443);
        form.setTlsCert(CRT_PEM);
        form.setTlsKey(KEY_PEM);
        form.setDatabaseMode("external");
        form.setDbHost("pg.internal");
        form.setDbUsername("harbor");
        form.setDbPassword("test-db-password");
        form.setRedisMode("external");
        form.setRedisAddr("redis.internal:6379");
        form.setRedisUsername("robot");
        form.setRedisPassword("test-redis-password");

        submitAndWait(service(), harborRequest(form));

        completedOperation("SUCCESS");
        InOrder order = Mockito.inOrder(authorization, client, harborRegistry);
        order.verify(authorization).checkBearer(any(), eq(false));
        order.verify(client).applyTlsSecret("c1", "harbor", "harbor-tls", CRT_PEM, KEY_PEM);
        order.verify(client).applyHarborSecrets("c1", "harbor", "platform-harbor-secrets");
        order.verify(client).applyHarborExternalSecrets("c1", "harbor",
                true, "platform-harbor-external-db", "test-db-password",
                true, "platform-harbor-external-redis", "robot", "test-redis-password");
        order.verify(authorization).checkBearer(any(), eq(false));
        order.verify(client).applyComponent(eq("c1"), eq("harbor"), eq("INSTALL"), any());
        order.verify(harborRegistry).ensureAll("c1", "harbor.example.com:30443", true, true);
        verify(client, never()).clearExternalGatewayListeners(any(), any());
        verify(harborRegistry, never()).refreshGcSchedule(any(), any(), ArgumentMatchers.anyBoolean());
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getValuesSnapshot()).doesNotContain(
                "test-db-password", "test-redis-password", "BEGIN CERTIFICATE", "PRIVATE KEY");
    }

    /** 监控和追踪都失败时仍应写入成功，Telemetry 必须使用本次表单采样率。 */
    @Test
    void otelAttemptsTelemetryEvenAfterMonitorFailureAndKeepsSuccess() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(eq("c1"), eq("otel-operator"), eq("INSTALL"), any())).thenReturn(successResult());
        when(client.applyOtelServiceMonitor("c1", "monitor")).thenThrow(new IllegalStateException("监控未就绪"));
        when(client.applyOtelTelemetry("c1", "istio-system", "platform-tracing-ingress", "external-gateway", 24, true))
                .thenThrow(new IllegalStateException("追踪未就绪"));
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "otel-operator", "INSTALL", null, Map.of());
        OtelInstallRequest otel = baseOtel();
        otel.setSamplingPercentage(24);
        request.setOtel(otel);

        submitAndWait(service(), request);

        completedOperation("SUCCESS");
        InOrder order = Mockito.inOrder(client, mapper);
        order.verify(client).applyComponent(eq("c1"), eq("otel-operator"), eq("INSTALL"), any());
        order.verify(client).applyOtelServiceMonitor("c1", "monitor");
        order.verify(client).applyOtelTelemetry("c1", "istio-system",
                "platform-tracing-ingress", "external-gateway", 24, true);
        order.verify(mapper).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())));
    }

    /** 未配置 HTTPS 时网关写入失败只告警，之后仍用 OTel 成功快照中的采样率配置追踪。 */
    @Test
    void istioWithoutHttpsStillTriesTelemetryAfterGatewayFailure() throws InterruptedException {
        PlatformComponentOperation last = new PlatformComponentOperation();
        last.setValuesSnapshot("""
                {"__platform":{"otel":{"samplingPercentage":35}}}
                """);
        when(mapper.selectLatestSuccess("c1", "otel-operator")).thenReturn(last);
        when(client.ensureExternalGateway(eq("c1"), eq("istio-system"), eq("external-gateway"),
                eq("external-gateway"), any(), ArgumentMatchers.<Map<String, String>>any()))
                .thenThrow(new IllegalStateException("Gateway 未就绪"));

        submitAndWait(service(), istioRequest(null));

        assertThat(completedOperation("SUCCESS").getMessage()).contains("external-gateway")
                .doesNotContain("Gateway 未就绪");
        InOrder order = Mockito.inOrder(client);
        order.verify(client).ensureExternalGateway(eq("c1"), eq("istio-system"), eq("external-gateway"),
                eq("external-gateway"), any(), ArgumentMatchers.<Map<String, String>>any());
        order.verify(client).applyOtelTelemetry("c1", "istio-system",
                "platform-tracing-ingress", "external-gateway", 35, true);
    }

    /** 安装后探测失败只追加待探测提示，保留执行面消息和成功状态。 */
    @Test
    void gpuPostInstallProbeFailureKeepsHelmNoticeAndSuccess() throws InterruptedException {
        GpuOperatorPreflightDTO initial = gpuPreflight();
        when(client.gpuPreflight("c1")).thenReturn(initial).thenThrow(new IllegalStateException("探测超时"));
        ComponentInstallResultDTO result = successResult();
        result.setMessage("驱动正在初始化");
        when(client.applyComponent(eq("c1"), eq("gpu-operator"), eq("INSTALL"), any())).thenReturn(result);

        submitAndWait(service(), new ComponentApplyRequest("c1", "gpu-operator", "INSTALL", null, Map.of()));

        PlatformComponentOperation done = completedOperation("SUCCESS");
        assertThat(done.getMessage()).containsSubsequence("驱动正在初始化", "节点状态待重新探测")
                .doesNotContain("探测超时", "CUDA 验收待执行");
        verify(client, Mockito.times(2)).gpuPreflight("c1");
    }

    /** 第一次刷新抛错也要继续刷新集群能力，两个异常都不能导致第三次状态写入。 */
    @Test
    void refreshFailuresAreIndependentAndCannotOverwriteSuccess() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(client.applyComponent(eq("c1"), eq("metrics-server"), eq("INSTALL"), any())).thenReturn(successResult());
        when(components.refresh("c1")).thenThrow(new IllegalStateException("探测失败"));
        doThrow(new IllegalStateException("能力刷新失败")).when(clusterService).refreshCapabilityQuietly("c1");

        submitAndWait(service(), new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()));

        completedOperation("SUCCESS");
        InOrder order = Mockito.inOrder(mapper, components, clusterService);
        order.verify(mapper).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())));
        order.verify(components).refresh("c1");
        order.verify(clusterService).refreshCapabilityQuietly("c1");
    }

    /** 真实业务集群配方只下发 KPS，重试清空存储选项后不能恢复失败快照里的旧节点和存储类。 */
    @Test
    void businessPrometheusRetryClearsOldSelectionsAndOnlyWritesRemoteMetrics() throws Exception {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        when(clusterService.requireName("c1")).thenReturn("business-one");
        PlatformComponentOperation failed = new PlatformComponentOperation();
        failed.setValuesSnapshot("""
                {"platform-kps":{"prometheus":{"prometheusSpec":{
                  "nodeSelector":{"kubernetes.io/hostname":"old-node","zone":"east"},
                  "storageSpec":{"volumeClaimTemplate":{"spec":{"storageClassName":"old-class"}}}}}},
                  "__platform":{"alertWebhookUrl":"http://prev:8090/api/alert/webhook",
                    "thanosReceiveUrl":"http://old-receiver","thanosInstall":{"secretName":"unused"}}}
                """);
        when(mapper.selectLatestAttempt("c1", "prometheus-operator")).thenReturn(failed);
        when(client.applyComponent(eq("c1"), eq("prometheus-operator"), eq("INSTALL"), any()))
                .thenReturn(monitoringSuccess("platform-kps"));
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "prometheus-operator", "INSTALL", null,
                Map.of("prometheus.prometheusSpec.nodeSelector", "",
                        "prometheus.prometheusSpec.storageSpec.volumeClaimTemplate.spec.storageClassName", ""));
        request.setThanosReceiveUrl("  https://metrics.example/api/v1/receive  ");
        ComponentInstallService service = service(new ComponentRecipeCatalog(), "Bearer webhook-test");

        submitAndWait(service, request);

        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.captor();
        InOrder order = Mockito.inOrder(client, mapper);
        ArgumentCaptor<PlatformComponentOperation> pending = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        order.verify(mapper).insert(pending.capture());
        order.verify(client).applyComponent(eq("c1"), eq("prometheus-operator"), eq("INSTALL"), releases.capture());
        order.verify(client).applyPlatformAlerting("c1", "monitor",
                "http://prev:8090/api/alert/webhook?clusterId=c1", "webhook-test");
        verify(client, never()).applyThanosObjstore(any(), any(), any(), any(), any(),
                ArgumentMatchers.anyBoolean(), any(), any());
        assertThat(releases.getValue()).extracting(ReleaseInstallSpecDTO::getReleaseName)
                .containsExactly("platform-kps");
        ObjectMapper json = new ObjectMapper();
        JsonNode snapshot = json.readTree(pending.getValue().getValuesSnapshot());
        assertThat(snapshot.at("/__platform/thanosReceiveUrl").asText())
                .isEqualTo("https://metrics.example/api/v1/receive");
        assertThat(snapshot.at("/__platform/thanosInstall").isMissingNode()).isTrue();
        assertThat(snapshot.toString()).doesNotContain("old-node", "old-class", "webhook-test");
        JsonNode values = json.valueToTree(releases.getValue().getFirst().getValues());
        assertThat(values).isEqualTo(snapshot.get("platform-kps"));
        JsonNode spec = values.at("/prometheus/prometheusSpec");
        assertThat(spec.at("/remoteWrite/0/url").asText()).isEqualTo("https://metrics.example/api/v1/receive");
        assertThat(spec.at("/externalLabels/cluster_name").asText()).isEqualTo("business-one");
        assertThat(spec.at("/nodeSelector/zone").asText()).isEqualTo("east");
        assertThat(values.at("/grafana/enabled").asBoolean()).isFalse();
        completedOperation("SUCCESS");
    }

    /** 管理集群升级要保留对象存储引用。只提交部分表单时，证书校验开关以新表单为准。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void managementPrometheusPreparesStorageBetweenChecksAndAlertsAfterBothReleases(boolean edit) throws Exception {
        PlatformComponentOperation previous = new PlatformComponentOperation();
        previous.setValuesSnapshot("""
                {"platform-kps":{},"platform-thanos":{},"__platform":{
                  "alertWebhookUrl":"https://gateway.example/api/alert/webhook",
                  "thanosInstall":{"namespace":"monitor","secretName":"obj-source","endpoint":"store:9000",
                    "bucket":"archive","insecureSkipVerify":true}}}
                """);
        when(mapper.selectLatestSuccess("c1", "prometheus-operator")).thenReturn(previous);
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("management-one");
        when(client.applyComponent(eq("c1"), eq("prometheus-operator"), eq("UPGRADE"), any()))
                .thenReturn(monitoringSuccess("platform-kps", "platform-thanos"));
        ComponentApplyRequest request = new ComponentApplyRequest(
                "c1", "prometheus-operator", "UPGRADE", null, Map.of());
        if (edit) {
            request.setThanosInstall(new ThanosInstallRequest(null, null, null, "new-bucket", false));
            request.setThanosReceiveUrl("https://external.example/receive");
        }
        ComponentInstallService service = service(new ComponentRecipeCatalog(), "Bearer webhook-test");

        submitAndWait(service, request);

        InOrder order = Mockito.inOrder(mapper, authorization, client);
        ArgumentCaptor<PlatformComponentOperation> pending = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        order.verify(mapper).insert(pending.capture());
        order.verify(authorization).checkBearer(any(), eq(false));
        String bucket = edit ? "new-bucket" : "archive";
        order.verify(client).applyThanosObjstore("c1", "monitor", "obj-source", "store:9000", bucket, !edit,
                "monitor", "platform-thanos-objstore");
        order.verify(authorization).checkBearer(any(), eq(false));
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> specs = ArgumentCaptor.captor();
        order.verify(client).applyComponent(eq("c1"), eq("prometheus-operator"), eq("UPGRADE"), specs.capture());
        order.verify(client).applyPlatformAlerting("c1", "monitor",
                "https://gateway.example/api/alert/webhook?clusterId=c1", "webhook-test");
        order.verify(mapper).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())));
        assertThat(specs.getValue()).extracting(ReleaseInstallSpecDTO::getReleaseName)
                .containsExactly("platform-kps", "platform-thanos");
        assertThat(pending.getValue().getValuesSnapshot()).doesNotContain("webhook-test");
        ObjectMapper json = new ObjectMapper();
        JsonNode snapshot = json.readTree(pending.getValue().getValuesSnapshot());
        assertThat(snapshot.at("/__platform/thanosInstall/bucket").asText()).isEqualTo(bucket);
        assertThat(snapshot.at("/__platform/thanosInstall/insecureSkipVerify").booleanValue()).isEqualTo(!edit);
        // 管理集群保存用户的回填地址，实际 Chart 沿用配方固定的集群内地址。
        String internalUrl = "http://platform-thanos-receive.monitor.svc:10908/api/v1/receive";
        assertThat(snapshot.at("/__platform/thanosReceiveUrl").asText())
                .isEqualTo(edit ? "https://external.example/receive" : internalUrl);
        assertThat(snapshot.at("/platform-kps/prometheus/prometheusSpec/remoteWrite/0/url").asText())
                .isEqualTo(internalUrl);
        assertThat(snapshot.at("/platform-thanos/global/objstore/secretName").asText())
                .isEqualTo("platform-thanos-objstore");
        assertThat(snapshot.at("/platform-kps/grafana/enabled").asBoolean()).isTrue();
        assertThat(snapshot.get("platform-kps")).isEqualTo(json.valueToTree(specs.getValue().getFirst().getValues()));
        assertThat(snapshot.get("platform-thanos")).isEqualTo(json.valueToTree(specs.getValue().getLast().getValues()));
        completedOperation("SUCCESS");
    }

    /** 下发 Thanos 凭据后被撤权，第二次复核仍要拦住整批 release，不能触发告警联动。 */
    @Test
    void revokedManagementPrometheusCannotDispatchAfterThanosSecret() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("management-one");
        Mockito.doNothing().doThrow(new ComponentAuthorization.Denied("已撤销")).when(authorization)
                .checkBearer(any(), eq(false));
        ComponentApplyRequest request = new ComponentApplyRequest(
                "c1", "prometheus-operator", "INSTALL", null, Map.of(),
                "https://gateway.example/api/alert/webhook", null,
                new ThanosInstallRequest("monitor", "obj-source", "store:9000", "archive", false));
        submitAndWait(service(), request);

        InOrder order = Mockito.inOrder(client, authorization);
        order.verify(authorization).checkBearer(any(), eq(false));
        order.verify(client).applyThanosObjstore("c1", "monitor", "obj-source", "store:9000", "archive",
                false, "monitor", "platform-thanos-objstore");
        order.verify(authorization).checkBearer(any(), eq(false));
        verify(client, never()).applyComponent(any(), any(), any(), any());
        verify(client, never()).applyPlatformAlerting(any(), any(), any(), any());
        assertThat(completedOperation("CANCELED").getLogTail()).contains("platform-kps", "platform-thanos");
    }

    /** 监控栈已有卷时必须在操作入库前拒绝更换存储类。 */
    @Test
    void prometheusCannotReplaceAnExistingVolumeDuringUpgrade() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        PlatformComponentOperation success = new PlatformComponentOperation();
        success.setValuesSnapshot("""
                {"platform-kps":{"prometheus":{"prometheusSpec":{"storageSpec":{
                  "volumeClaimTemplate":{"spec":{"storageClassName":"pinned"}}}}}}}
                """);
        when(mapper.selectLatestSuccess("c1", "prometheus-operator")).thenReturn(success);
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "prometheus-operator", "UPGRADE", null,
                Map.of("prometheus.prometheusSpec.storageSpec.volumeClaimTemplate.spec.storageClassName", "other"),
                "https://gateway.example/api/alert/webhook", "http://receive");

        assertThatThrownBy(() -> service().apply(request, "admin")).hasMessageContaining("已有持久卷");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    /** 通用模板也认识远程写入地址。没有专项处理器时，仍可引用旧变量，且不会触发告警联动。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sharedThanosPlaceholderRetainsItsMeaningOutsidePrometheus(boolean supplied) throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentRecipeCatalog catalog = mock(ComponentRecipeCatalog.class);
        ReleaseSpec release = new ReleaseSpec("platform-metrics-server", "kube-system", "metrics-server", "1.0.0",
                Map.of("receiver", "${thanos.receive.url}"), Map.of());
        when(catalog.recipeOf("metrics-server", "BUSINESS"))
                .thenReturn(ComponentRecipe.builder("BUSINESS", List.of(release)).build());
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of());
        ComponentInstallService service = service(catalog);
        if (!supplied) {
            // 已知但为空的变量必须报错，不能当成未知占位符交给运行时处理。
            assertThatThrownBy(() -> service.apply(request, "admin"))
                    .hasMessageContaining("values 占位符解析为空：thanos.receive.url");
            verify(mapper, never()).insert(any());
            return;
        }
        request.setThanosReceiveUrl("  https://metrics.example/receive   ");
        when(client.applyComponent(any(), any(), any(), any())).thenReturn(successResult());
        submitAndWait(service, request);

        ArgumentCaptor<List<ReleaseInstallSpecDTO>> releases = ArgumentCaptor.captor();
        verify(client).applyComponent(eq("c1"), eq("metrics-server"), eq("INSTALL"), releases.capture());
        assertThat(releases.getValue().getFirst().getValues())
                .containsEntry("receiver", "https://metrics.example/receive");
        verify(client, never()).applyPlatformAlerting(any(), any(), any(), any());
        completedOperation("SUCCESS");
    }

    /** 通用 Chart 与 Tekton 的模板默认值保持可见，不能错误执行其他组件的凭据或监控步骤。 */
    @ParameterizedTest
    @CsvSource({"metrics-server,BUSINESS", "cert-manager,MANAGEMENT", "tekton,BUSINESS", "csi-driver-nfs,MANAGEMENT"})
    void ordinaryChartsRetainReleaseOrderAndIgnoreUnrelatedForms(String code, String profile) throws Exception {
        ComponentRecipeCatalog catalog = new ComponentRecipeCatalog();
        when(clusterService.requireProfile("c1")).thenReturn(profile);
        when(clusterService.requireName("c1")).thenReturn("one");
        when(client.applyComponent(eq("c1"), eq(code), eq("INSTALL"), any())).thenReturn(successResult());
        ComponentApplyRequest request = new ComponentApplyRequest("c1", code, null, null,
                Map.of("storageClass.parameters.server", "nfs.example", "storageClass.parameters.share", "/data"));
        request.setSeaweed(new SeaweedInstallRequest());
        request.setHarbor(new HarborInstallRequest());
        request.setThanosInstall(new ThanosInstallRequest());
        request.setOtel(new OtelInstallRequest());

        submitAndWait(service(catalog), request);

        ArgumentCaptor<List<ReleaseInstallSpecDTO>> sent = ArgumentCaptor.captor();
        verify(client).applyComponent(eq("c1"), eq(code), eq("INSTALL"), sent.capture());
        Mockito.verifyNoMoreInteractions(client);
        List<ReleaseSpec> expected = catalog.recipeOf(code, profile).releases();
        assertThat(sent.getValue()).extracting(ReleaseInstallSpecDTO::getReleaseName)
                .containsExactlyElementsOf(expected.stream().map(ReleaseSpec::releaseName).toList());
        assertThat(sent.getValue()).extracting(ReleaseInstallSpecDTO::getChartCode)
                .containsExactlyElementsOf(expected.stream().map(ReleaseSpec::chartCode).toList());
        ArgumentCaptor<PlatformComponentOperation> operation = ArgumentCaptor.captor();
        verify(mapper).insert(operation.capture());
        JsonNode snapshot = new ObjectMapper().readTree(operation.getValue().getValuesSnapshot());
        JsonNode platform = snapshot.get("__platform");
        assertThat(platform.has("imageSource")).isTrue();
        assertThat(platform.size()).isEqualTo("tekton".equals(code) ? 2 : 1);
        if ("tekton".equals(code)) {
            assertThat(platform.get("tektonProfile").asText()).isEqualTo("all");
            assertThat(sent.getValue().getFirst().getValues()).doesNotContainKey("extraObjects");
            assertThat(sent.getValue().getLast().getValues()).containsKey("extraObjects");
        }
        completedOperation("SUCCESS");
    }

    /** 错交的 Istio 表单优先于本组件的业务表单校验，且不能在拒绝前发放任何存储凭据。 */
    @ParameterizedTest
    @ValueSource(strings = {"metrics-server", "prometheus-operator", "calico", "harbor", "seaweedfs", "tekton"})
    void onlyIstioMaySubmitGatewayHttpsSettings(String code) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", code, "INSTALL", null, Map.of());
        request.setIstioHttps(new IstioHttpsInstallRequest("app.example", "cert", null, null));
        request.setTektonProfile("invalid");

        assertThatThrownBy(() -> service().apply(request, "admin")).hasMessageContaining("只有 Istio 组件");
        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client, objectStorage, storageClasses);
    }

    /** 拼错的卸载动作必须在 GPU 探测、依赖检查或表单准备之前被拒绝，不能变成安装任务。 */
    @ParameterizedTest
    @MethodSource("recipeCodes")
    void lowercaseUninstallNeverReachesAnyComponent(String code) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", code, "uninstall", null, Map.of());

        assertThatThrownBy(() -> service().apply(request, "admin"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("不支持此操作");

        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client, authorization, components, objectStorage, storageClasses, k8s);
    }

    /** 仅缺省动作沿用安装语义。显式的空白、拼写错误和未知操作不能入库或下发。 */
    @ParameterizedTest
    @ValueSource(strings = {"", " ", "INSTALL ", " UNINSTALL", "Upgrade", "DELETE", "UPGRAED"})
    void invalidActionCannotStartAnOrdinaryInstall(String action) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "metrics-server", action, null, Map.of());

        assertThatThrownBy(() -> service().apply(request, "admin"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("不支持此操作");

        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client, authorization);
    }

    /** 动作名称合法也要核对组件范围，拒绝的请求不应进入 GPU 探测或 OTel 依赖检查。 */
    @ParameterizedTest
    @CsvSource({"metrics-server,REUSE", "longhorn,REUSE", "longhorn,EDIT", "gpu-operator,EDIT",
            "gpu-operator,UNINSTALL", "otel-operator,UNINSTALL"})
    void supportedActionsAreRestrictedToTheirComponents(String code, String action) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", code, action, null, Map.of());

        assertThatThrownBy(() -> service().apply(request, "admin")).isInstanceOf(CloudPlatformException.class);

        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client, authorization, components, objectStorage, storageClasses);
    }

    /** 当前画像没有声明的操作必须在准备资源前拒绝，缺省的 INSTALL 也要校验。 */
    @ParameterizedTest
    @CsvSource({"gpu-operator,REUSE", "longhorn,UNINSTALL", "metrics-server,", "metrics-server,INSTALL",
            "metrics-server,EDIT", "metrics-server,UPGRADE", "metrics-server,UNINSTALL"})
    void actionRequiresDeclarationInTheSelectedRecipe(String code, String action) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentRecipeCatalog catalog = mock(ComponentRecipeCatalog.class);
        ComponentRecipe original = new ComponentRecipeCatalog().recipeOf(code, "BUSINESS");
        ComponentRecipe disabled = ComponentRecipe.builder("BUSINESS", original.releases())
                .requires(original.requires())
                .supportedActions(Set.of()).build();
        when(catalog.recipeOf(code, "BUSINESS")).thenReturn(disabled);
        ComponentApplyRequest request = new ComponentApplyRequest("c1", code, action, null, Map.of());

        assertThatThrownBy(() -> service(catalog).apply(request, "admin"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("不支持此操作");

        verify(mapper, never()).selectLatestSuccess(anyString(), anyString());
        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client, authorization, components, objectStorage, storageClasses);
    }

    /** 成功卸载后不沿用卸载快照里的官方镜像，新安装走默认平台来源。 */
    @Test
    void reinstallDoesNotRestoreAnUninstallSnapshot() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        PlatformComponentOperation removed = new PlatformComponentOperation();
        removed.setAction("UNINSTALL");
        removed.setValuesSnapshot("{\"__platform\":{\"imageSource\":\"OFFICIAL\"}}");
        when(mapper.selectLatestSuccess("c1", "longhorn")).thenReturn(removed);
        when(mapper.selectLatestAttempt("c1", "longhorn")).thenReturn(removed);
        when(client.applyComponent(anyString(), anyString(), anyString(), any())).thenReturn(successResult());
        Map<String, Object> plan = Map.of("nodes", List.of("n1"), "diskPath", "/mnt/new-disk",
                "replicas", 1, "reservedPercentage", 10);

        submitAndWait(service(), new ComponentApplyRequest("c1", "longhorn", "INSTALL", null, Map.of("longhorn", plan)));

        verify(imageRegistry).resolve("c1");
        ArgumentCaptor<PlatformComponentOperation> record = ArgumentCaptor.forClass(PlatformComponentOperation.class);
        verify(mapper).insert(record.capture());
        assertThat(record.getValue().getFromVersion()).isNull();
        assertThat(record.getValue().getValuesSnapshot()).contains("\"imageSource\":\"PLATFORM\"", "/mnt/new-disk");
    }

    /** 已卸载组件的旧成功记录不再提供编辑或升级资格，原始成功历史仍可查询。 */
    @ParameterizedTest
    @ValueSource(strings = {"EDIT", "UPGRADE"})
    void removedReleaseNoLongerProvidesAnUpgradeBaseline(String action) {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        PlatformComponentOperation removed = new PlatformComponentOperation();
        removed.setAction("UNINSTALL");
        when(mapper.selectLatestSuccess("c1", "metrics-server")).thenReturn(removed);
        ComponentInstallService service = service();

        assertThatThrownBy(() -> service.apply(new ComponentApplyRequest("c1", "metrics-server", action, null,
                Map.of()), "admin")).hasMessageContaining("不是平台安装");
        assertThat(service.latest("c1", "metrics-server")).isSameAs(removed);
        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client);
    }

    /** 直接发送兼容的 EDIT 也不允许接管没有平台记录的发布。 */
    @Test
    void editDoesNotBypassOwnershipOnFirstRequest() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "metrics-server", "EDIT", null, Map.of());
        assertThatThrownBy(() -> service().apply(request, "admin")).hasMessageContaining("不是平台安装");
        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client);
    }

    @Test
    void uninstalledTelemetryDoesNotSupplyAValueForNewGateways() {
        PlatformComponentOperation removed = new PlatformComponentOperation();
        removed.setAction("UNINSTALL");
        removed.setValuesSnapshot("{\"__platform\":{\"otel\":{\"samplingPercentage\":66}}}");
        when(mapper.selectLatestSuccess("c1", "otel-operator")).thenReturn(removed);
        assertThat(service().otelSamplingPercentage("c1")).isEqualTo(10);
    }

    /** 预检或资源版本缺失时不能只凭发布名下发卸载。 */
    @Test
    void confirmationWithoutPreflightCannotStartUninstall() {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        PlatformComponentOperation installed = new PlatformComponentOperation();
        installed.setAction("INSTALL");
        installed.setId(12L);
        when(mapper.selectLatestSuccess("c1", "longhorn")).thenReturn(installed);
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "longhorn", "UNINSTALL", null,
                Map.of("confirmRelease", "platform-longhorn"));

        assertThatThrownBy(() -> service().apply(request, "admin")).hasMessageContaining("预检");
        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client);
    }

    /** 两种画像使用相同的固定发布。页面只能确认预检目标，实际下发必须使用执行面返回的版本。 */
    @ParameterizedTest
    @ValueSource(strings = {"BUSINESS", "MANAGEMENT"})
    void metricsUninstallBindsTargetAndRefreshesCapabilities(String profile) throws InterruptedException {
        ownedMetrics(profile);
        ComponentInstallService service = service();
        ComponentUninstallPreview preview = service.uninstallPreflight(
                new ComponentUninstallPreview.Query("c1", "metrics-server"));
        ComponentUninstallTarget target = new ComponentUninstallTarget(
                "kube-system", "platform-metrics-server", "metrics-server", "3.14.0");
        assertThat(preview.blockReason()).isNull();
        assertThat(preview.releases()).containsExactly(target);
        assertThat(preview.confirmRelease()).isEqualTo(target.releaseName());
        assertThat(preview.impact()).contains("metrics.k8s.io", "kubectl top", "HPA");
        assertThat(preview.retained()).contains("工作负载", "HPA");
        assertThat(preview.revision()).matches("[a-f0-9]{64}").isNotEqualTo("a".repeat(64));
        verify(mapper, never()).insert(any());

        when(client.applyComponent(eq("c1"), eq("metrics-server"), eq("UNINSTALL"), any())).thenReturn(successResult());
        submitAndWait(service, metricsConfirmation(preview));
        verify(client, Mockito.times(2)).uninstallPreflight("c1", "metrics-server", List.of(target.spec(Map.of())));
        verify(client).applyComponent("c1", "metrics-server", "UNINSTALL", List.of(target.spec(Map.of(
                "confirmRelease", "platform-metrics-server", "uninstallRevision", "a".repeat(64)))));
        verify(authorization, Mockito.times(2)).checkBearer(any(), eq(true));
        verify(clusterRows).lockLifecycle("c1");
        ArgumentCaptor<PlatformComponentOperation> record = ArgumentCaptor.captor();
        verify(mapper).insert(record.capture());
        assertThat(record.getValue().getFromVersion()).isEqualTo("3.14.0");
        assertThat(record.getValue().getValuesSnapshot()).isNull();
        assertThat(record.getValue().getReleaseNames()).isEqualTo("[\"platform-metrics-server\"]");
        assertThat(completedOperation("SUCCESS").getLogTail()).contains("platform-metrics-server：成功");
        verify(components).refresh("c1");
        verify(clusterService).refreshCapabilityQuietly("c1");
        Mockito.verifyNoInteractions(imageRegistry, storageClasses, objectStorage, harborRegistry);
    }

    private static ComponentApplyRequest metricsConfirmation(ComponentUninstallPreview preview) {
        return new ComponentApplyRequest("c1", "metrics-server", "UNINSTALL", null,
                Map.of("confirmRelease", preview.confirmRelease(), "uninstallRevision", preview.revision()));
    }

    /** 缺少平台安装记录、确认后新增资源指标依赖或发布被替换时，均不得登记卸载操作。 */
    @ParameterizedTest
    @ValueSource(strings = {"external", "hpa", "changed", "unverifiable"})
    void metricsUninstallStopsBeforeRegistrationIfUnconfirmed(String scenario) {
        ownedMetrics("BUSINESS");
        ComponentInstallService service = service();
        ComponentUninstallPreview.Query query = new ComponentUninstallPreview.Query("c1", "metrics-server");
        if ("external".equals(scenario)) {
            when(mapper.selectLatestSuccess("c1", "metrics-server")).thenReturn(null);
            assertThat(service.uninstallPreflight(query).blockReason()).contains("平台安装记录");
            Mockito.verifyNoInteractions(client);
        } else {
            ComponentUninstallPreview preview = service.uninstallPreflight(query);
            assertThat(preview.blockReason()).isNull();
            ComponentUninstallCheck check = switch (scenario) {
                case "hpa" -> new ComponentUninstallCheck(null, "HPA 使用资源指标");
                case "changed" -> new ComponentUninstallCheck("c".repeat(64), null);
                default -> new ComponentUninstallCheck(null, "无法核实资源归属");
            };
            when(client.uninstallPreflight(eq("c1"), eq("metrics-server"), any())).thenReturn(check);
            assertThatThrownBy(() -> service.apply(metricsConfirmation(preview), "admin"))
                    .hasMessageContaining(check.blockReason() == null ? "重新预检" : check.blockReason());
        }
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    /** 卸载成功后只能从当前配方重新安装，不能从上轮快照恢复副本数、旧镜像来源或确认参数。 */
    @Test
    void metricsReinstallUsesCurrentRecipeWithoutOldOverrides() throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        PlatformComponentOperation removed = new PlatformComponentOperation();
        removed.setComponentCode("metrics-server");
        removed.setId(9L);
        removed.setStatus("SUCCESS");
        when(mapper.selectLatestSuccess("c1", "metrics-server")).thenReturn(removed);
        // 工作线程重新读取时必须看到本次 RUNNING，不能一直返回上轮的成功卸载记录。
        currentOperations.set(List.of(removed));
        removed.setAction("UNINSTALL");
        removed.setValuesSnapshot("{\"platform-metrics-server\":{\"replicas\":7},"
                + "\"__platform\":{\"imageSource\":\"OFFICIAL\"}}");
        when(client.applyComponent(eq("c1"), eq("metrics-server"), eq("INSTALL"), any())).thenReturn(successResult());
        submitAndWait(service(), new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()));
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> sent = ArgumentCaptor.captor();
        verify(client).applyComponent(eq("c1"), eq("metrics-server"), eq("INSTALL"), sent.capture());
        assertThat(sent.getValue().getFirst().getValues()).containsEntry("replicas", 1)
                .containsEntry("fullnameOverride", "metrics-server")
                .doesNotContainKeys("confirmRelease", "uninstallRevision");
        ArgumentCaptor<PlatformComponentOperation> record = ArgumentCaptor.captor();
        verify(mapper).insert(record.capture());
        assertThat(record.getValue().getFromVersion()).isNull();
        assertThat(record.getValue().getValuesSnapshot()).contains("\"imageSource\":\"PLATFORM\"");
        completedOperation("SUCCESS");
        verify(components).refresh("c1");
        verify(clusterService).refreshCapabilityQuietly("c1");
    }

    /** 模拟平台安装及实际提交后的记录变化，版本号由真实预检和配方生成。 */
    private PlatformComponentOperation ownedLonghorn() {
        return ownedRelease("longhorn", "BUSINESS", "1.11.0");
    }

    private PlatformComponentOperation ownedMetrics(String profile) {
        return ownedRelease("metrics-server", profile, "3.14.0");
    }

    private PlatformComponentOperation ownedRelease(String code, String profile, String version) {
        when(clusterService.requireProfile("c1")).thenReturn(profile);
        when(clusterService.requireName("c1")).thenReturn("业务集群");
        PlatformComponentOperation installed = new PlatformComponentOperation();
        installed.setId(9L);
        installed.setAction("INSTALL");
        installed.setComponentCode(code);
        installed.setProfile(profile);
        installed.setStatus("SUCCESS");
        installed.setReleaseNames("[\"platform-" + code + "\"]");
        installed.setToVersion(version);
        installed.setValuesSnapshot("{\"__platform\":{\"imageSource\":\"OFFICIAL\"}}");
        when(mapper.selectLatestSuccess("c1", code)).thenReturn(installed);
        AtomicReference<PlatformComponentOperation> latest = new AtomicReference<>(installed);
        when(mapper.selectLatestPerComponent("c1")).thenAnswer(invocation -> List.of(latest.get()));
        doAnswer(invocation -> {
            PlatformComponentOperation op = invocation.getArgument(0);
            if ("RUNNING".equals(op.getStatus())) {
                op.setComponentCode(code);
                op.setAction("UNINSTALL");
                latest.set(op);
            }
            return 1;
        }).when(mapper).updateById(any());
        when(client.uninstallPreflight(eq("c1"), eq(code), any()))
                .thenReturn(new ComponentUninstallCheck("a".repeat(64), null));
        return installed;
    }

    private static ComponentApplyRequest confirmedRemoval(ComponentInstallService service) {
        ComponentUninstallPreview preview = service.uninstallPreflight(new ComponentUninstallPreview.Query("c1", "longhorn"));
        assertThat(preview.blockReason()).isNull();
        assertThat(preview.releases()).containsExactly(LonghornPlan.UNINSTALL_TARGET);
        assertThat(preview.confirmRelease()).isEqualTo(LonghornPlan.RELEASE);
        assertThat(preview.revision()).matches("[a-f0-9]{64}");
        assertThat(preview.clusterName()).isEqualTo("业务集群");
        assertThat(preview.impact()).contains("Longhorn");
        assertThat(preview.retained()).contains("磁盘");
        return new ComponentApplyRequest("c1", "longhorn", "UNINSTALL", null,
                Map.of("confirmRelease", preview.confirmRelease(), "uninstallRevision", preview.revision()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"external", "removed", "reused", "otherProfile", "unknown", "releaseMismatch",
            "notSupported", "inFlight", "blocked", "missing", "malformed", "blankReason", "exception"})
    void previewFailsClosedWithNoWrites(String scenario) {
        PlatformComponentOperation installed = ownedLonghorn();
        String code = "longhorn";
        switch (scenario) {
            case "external" -> when(mapper.selectLatestSuccess("c1", "longhorn")).thenReturn(null);
            case "removed" -> installed.setAction("UNINSTALL");
            case "reused" -> installed.setAction("REUSE");
            case "otherProfile" -> installed.setProfile("MANAGEMENT");
            case "unknown" -> installed.setAction("other");
            case "releaseMismatch" -> installed.setReleaseNames("[\"external\"]");
            case "notSupported" -> code = "istio";
            case "inFlight" -> installed.setStatus("RUNNING");
            case "blocked" -> when(client.uninstallPreflight(any(), any(), any()))
                    .thenReturn(new ComponentUninstallCheck(null, "存在保留卷"));
            case "missing" -> when(client.uninstallPreflight(any(), any(), any())).thenReturn(null);
            case "blankReason" -> when(client.uninstallPreflight(any(), any(), any()))
                    .thenReturn(new ComponentUninstallCheck("a".repeat(64), " "));
            case "malformed" -> when(client.uninstallPreflight(any(), any(), any()))
                    .thenReturn(new ComponentUninstallCheck("partial", null));
            case "exception" -> when(client.uninstallPreflight(any(), any(), any()))
                    .thenThrow(new IllegalStateException("private-credentials"));
            default -> throw new AssertionError(scenario);
        }
        ComponentUninstallPreview preview = service().uninstallPreflight(new ComponentUninstallPreview.Query("c1", code));
        assertThat(preview.blockReason()).isNotBlank().doesNotContain("private-");
        if ("blocked".equals(scenario)) {
            assertThat(preview.blockReason()).contains("保留卷");
        }
        assertThat(preview.revision()).isNull();
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
        Mockito.verifyNoInteractions(clusterRows, imageRegistry, objectStorage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirmation", "resource", "operation", "clusterName", "image", "probeError"})
    void staleOrChangedConfirmationIsRejectedBeforeDispatch(String change) {
        PlatformComponentOperation installed = ownedLonghorn();
        ComponentInstallService service = service();
        ComponentApplyRequest request = confirmedRemoval(service);
        switch (change) {
            case "confirmation" -> request.setEditableValues(Map.of("confirmRelease", " platform-longhorn",
                    "uninstallRevision", request.getEditableValues().get("uninstallRevision")));
            case "resource" -> when(client.uninstallPreflight(any(), any(), any()))
                    .thenReturn(new ComponentUninstallCheck("b".repeat(64), null));
            case "operation" -> installed.setId(18L);
            case "clusterName" -> when(clusterService.requireName("c1")).thenReturn("new-name");
            case "image" -> request.setEditableValues(Map.of("confirmRelease", "platform-longhorn",
                    "uninstallRevision", request.getEditableValues().get("uninstallRevision"), "image", "unexpected"));
            case "probeError" -> when(client.uninstallPreflight(any(), any(), any()))
                    .thenThrow(new IllegalStateException("private-details"));
            default -> throw new AssertionError(change);
        }
        assertThatThrownBy(() -> service.apply(request, "admin")).isInstanceOf(CloudPlatformException.class)
                .hasMessageNotContaining("private-");
        verify(mapper, never()).insert(any());
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    /** 首次安装未通过验收，随后卸载也失败，仍只能在实际归属复核成功后重试卸载。 */
    @Test
    void retryAfterFailedInstallAndUninstallUsesTheOriginalPlanWithoutInstallationHooks() throws Exception {
        PlatformComponentOperation attempt = ownedLonghorn();
        attempt.setStatus("FAILED");
        when(mapper.selectLatestSuccess("c1", "longhorn")).thenReturn(null);
        when(mapper.selectLatestAttempt("c1", "longhorn")).thenReturn(attempt);
        when(mapper.countAttempted("c1", "longhorn")).thenReturn(1);
        PlatformComponentOperation failedRemoval = new PlatformComponentOperation();
        failedRemoval.setComponentCode("longhorn");
        failedRemoval.setId(10L);
        failedRemoval.setAction("UNINSTALL");
        failedRemoval.setStatus("FAILED");
        PlatformComponentOperation running = new PlatformComponentOperation();
        running.setId(1L);
        running.setStatus("RUNNING");
        running.setComponentCode("longhorn");
        when(mapper.selectLatestPerComponent("c1")).thenReturn(List.of(failedRemoval),
                List.of(failedRemoval), List.of(failedRemoval), List.of(running));
        ComponentInstallService service = service();
        ComponentApplyRequest request = confirmedRemoval(service);
        request.setImageSource("PLATFORM");
        request.setThanosReceiveUrl("http://ignore:private-password@example.test");
        ComponentInstallResultDTO result = successResult();
        result.getReleases().getFirst().setReleaseName("platform-longhorn");
        when(client.applyComponent(eq("c1"), eq("longhorn"), eq("UNINSTALL"), any())).thenReturn(result);

        submitAndWait(service, request);

        completedOperation("SUCCESS");
        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.captor();
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getValuesSnapshot()).isNull();
        assertThat(saved.getValue().getReleaseNames()).isEqualTo("[\"platform-longhorn\"]");
        assertThat(saved.getValue().getToVersion()).isNull();
        assertThat(saved.getValue().getFromVersion()).isNull();
        assertThat(saved.getValue().getOperator()).isEqualTo("admin");
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> captured = ArgumentCaptor.captor();
        verify(client).applyComponent(eq("c1"), eq("longhorn"), eq("UNINSTALL"), captured.capture());
        assertThat(captured.getValue()).hasSize(1);
        assertThat(captured.getValue().getFirst().getValues()).containsOnlyKeys("confirmRelease", "uninstallRevision");
        verify(client, Mockito.times(2)).uninstallPreflight(eq("c1"), eq("longhorn"), any());
        Mockito.verifyNoInteractions(imageRegistry, storageClasses, objectStorage, harborRegistry);
        verify(authorization, Mockito.times(2)).checkBearer(any(), eq(true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void revokedAdministratorBeforeOrAfterWorkerChecksCannotUninstall(boolean first) throws Exception {
        ownedLonghorn();
        ComponentInstallService service = service();
        ComponentApplyRequest request = confirmedRemoval(service);
        if (first) {
            doThrow(new ComponentAuthorization.Denied("权限已撤销")).when(authorization).checkBearer(any(), eq(true));
        } else {
            Mockito.doNothing().doThrow(new ComponentAuthorization.Denied("权限已撤销"))
                    .when(authorization).checkBearer(any(), eq(true));
        }
        submitAndWait(service, request);

        assertThat(completedOperation("CANCELED").getMessage()).contains("权限已撤销");
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"timeout,UNKNOWN", "missing,UNKNOWN", "invalid,UNKNOWN", "releaseChanged,UNKNOWN",
            "failed,FAILED", "refused,CANCELED", "uncertain,UNKNOWN"})
    void uninstallResultIsRecordedOnceWithoutBlindRetries(String scenario, String status) throws Exception {
        ownedLonghorn();
        ComponentInstallService service = service();
        ComponentApplyRequest request = confirmedRemoval(service);
        ComponentInstallResultDTO result = successResult();
        ReleaseStatusDTO release = result.getReleases().getFirst();
        release.setReleaseName("platform-longhorn");
        switch (scenario) {
            case "missing" -> result = null;
            case "invalid" -> result.setReleases(List.of());
            case "releaseChanged" -> release.setReleaseName("other");
            case "failed", "refused", "uncertain" -> {
                result.setSuccess(false);
                release.setStatus("failed".equals(scenario) ? "FAILED" : "refused".equals(scenario) ? "SKIPPED" : "UNKNOWN");
            }
            case "timeout" -> when(client.applyComponent(any(), any(), any(), any()))
                    .thenThrow(new IllegalStateException("private-helm-output"));
            default -> throw new AssertionError(scenario);
        }
        if (!"timeout".equals(scenario)) {
            when(client.applyComponent(any(), any(), any(), any())).thenReturn(result);
        }
        submitAndWait(service, request);

        PlatformComponentOperation done = completedOperation(status);
        if ("UNKNOWN".equals(status)) {
            assertThat(done.getMessage()).contains("核对").doesNotContain("private-");
            verify(components).refresh("c1");
            verify(clusterService).refreshCapabilityQuietly("c1");
        }
        verify(client).applyComponent(eq("c1"), eq("longhorn"), eq("UNINSTALL"), any());
    }

    /** 明确部分删除、撤权中断和结果未知必须分开记账，不允许将前一项成功误报为整批成功。 */
    @ParameterizedTest
    @CsvSource({"SKIPPED,PARTIAL", "FAILED,PARTIAL", "UNKNOWN,UNKNOWN"})
    void batchRemovalKeepsTheCompleteOutcome(String second, String expected) {
        ComponentInstallResultDTO result = successResult();
        result.setSuccess(false);
        ReleaseStatusDTO first = result.getReleases().getFirst();
        ReleaseStatusDTO last = new ReleaseStatusDTO();
        last.setReleaseName("base");
        last.setStatus(second);
        result.setReleases(List.of(first, last));
        List<ComponentUninstallTarget> targets = List.of(
                new ComponentUninstallTarget("ns", first.getReleaseName(), "app", "1"),
                new ComponentUninstallTarget("ns", "base", "base", "1"));

        PlatformComponentOperation op = ComponentInstallService.uninstallResult(12L, targets, result);

        assertThat(op.getStatus()).isEqualTo(expected);
        assertThat(op.getMessage()).contains("核对");
        assertThat(op.getLogTail()).contains("platform-metrics-server：成功", "base：");
    }

    /** 执行面已卸载，残留标记的警告应进入成功记录，仍要重新探测集群。 */
    @Test
    void successfulLonghornUninstallPersistsCleanupWarningAndRefreshes() throws InterruptedException {
        ownedLonghorn();
        ComponentInstallService service = service();
        ComponentInstallResultDTO result = successResult();
        result.setMessage("Longhorn 已卸载，请核查节点标记");
        ReleaseStatusDTO release = result.getReleases().getFirst();
        release.setReleaseName("platform-longhorn");
        release.setMessage(result.getMessage());
        when(client.applyComponent(eq("c1"), eq("longhorn"), eq("UNINSTALL"), any())).thenReturn(result);
        ComponentApplyRequest request = confirmedRemoval(service);

        submitAndWait(service, request);

        PlatformComponentOperation done = completedOperation("SUCCESS");
        assertThat(done.getMessage()).contains("已卸载", "节点标记");
        assertThat(done.getLogTail()).contains("platform-longhorn", "成功", "节点标记");
        verify(components).refresh("c1");
        verify(clusterService).refreshCapabilityQuietly("c1");
        verify(client).applyComponent(eq("c1"), eq("longhorn"), eq("UNINSTALL"), any());
    }

    /** 以平台的实际发布名固定八种允许组合。引导和完整安装可以有两条记录，卸载只允许一次。 */
    @ParameterizedTest
    @CsvSource({
            "cert-manager,BUSINESS,cert-manager,platform-cert-manager,cert-manager,v1.21.2",
            "cert-manager,MANAGEMENT,cert-manager,platform-cert-manager,cert-manager,v1.21.2",
            "tekton,BUSINESS,tekton-operator,platform-tekton-operator,tekton-operator,0.81.2",
            "tekton,MANAGEMENT,tekton-operator,platform-tekton-operator,tekton-operator,0.81.2",
            "csi-driver-nfs,BUSINESS,kube-system,platform-csi-driver-nfs,csi-driver-nfs,4.13.6",
            "csi-driver-nfs,MANAGEMENT,kube-system,platform-csi-driver-nfs,csi-driver-nfs,4.13.6",
            "otel-operator,BUSINESS,opentelemetry-operator-system,platform-otel-operator,otel-operator,0.126.0",
            "prometheus-operator,BUSINESS,monitor,platform-kps,prometheus-operator,92.10.1"
    })
    void conditionalRemovalConfirmsOneOwnedTargetAndBypassesInstallSideEffects(
            String code, String profile, String namespace, String name, String chart, String version)
            throws InterruptedException {
        PlatformComponentOperation installed = ownedRelease(code, profile, version);
        boolean staged = Set.of("tekton", "csi-driver-nfs", "otel-operator").contains(code);
        installed.setReleaseNames(staged ? "[\"" + name + "\",\"" + name + "\"]" : "[\"" + name + "\"]");
        if ("cert-manager".equals(code)) {
            when(components.probeDependencies("c1")).thenReturn(List.of(absentOtel()));
        }
        ComponentInstallService service = service();
        ComponentUninstallTarget target = new ComponentUninstallTarget(namespace, name, chart, version);
        // 预检不登记操作。确认只发送预检的发布名和执行面版本，不能携带安装表单。
        ComponentUninstallPreview preview = service.uninstallPreflight(new ComponentUninstallPreview.Query("c1", code));
        assertThat(preview.blockReason()).isNull();
        assertThat(preview.releases()).containsExactly(target);
        assertThat(preview.confirmRelease()).isEqualTo(name);
        assertThat(preview.impact()).isNotBlank();
        assertThat(preview.retained()).contains("CRD");
        verify(mapper, never()).insert(any());

        when(client.applyComponent(eq("c1"), eq(code), eq("UNINSTALL"), any())).thenReturn(monitoringSuccess(name));
        submitAndWait(service, new ComponentApplyRequest("c1", code, "UNINSTALL", null,
                Map.of("confirmRelease", name, "uninstallRevision", preview.revision())));

        verify(client, Mockito.times(2)).uninstallPreflight("c1", code, List.of(target.spec(Map.of())));
        verify(client).applyComponent("c1", code, "UNINSTALL", List.of(target.spec(Map.of(
                "confirmRelease", name, "uninstallRevision", "a".repeat(64)))));
        Mockito.verifyNoMoreInteractions(client);
        verify(authorization, Mockito.times(2)).checkBearer(any(), eq(true));
        verify(clusterRows).lockLifecycle("c1");
        assertThat(completedOperation("SUCCESS").getLogTail()).contains(name + "：成功");
        verify(components).refresh("c1");
        verify(clusterService).refreshCapabilityQuietly("c1");
        Mockito.verifyNoInteractions(imageRegistry, storageClasses, objectStorage, harborRegistry);
    }

    /** 八种组合在卸载后均从当前表单重装，不能沿用旧版本、镜像来源或卸载确认参数。 */
    @ParameterizedTest
    @CsvSource({
            "cert-manager,BUSINESS,platform-cert-manager,1", "cert-manager,MANAGEMENT,platform-cert-manager,1",
            "tekton,BUSINESS,platform-tekton-operator,2", "tekton,MANAGEMENT,platform-tekton-operator,2",
            "csi-driver-nfs,BUSINESS,platform-csi-driver-nfs,2", "csi-driver-nfs,MANAGEMENT,platform-csi-driver-nfs,2",
            "otel-operator,BUSINESS,platform-otel-operator,2", "prometheus-operator,BUSINESS,platform-kps,1"
    })
    void reinstallAfterConditionalRemovalStartsANewCycle(String code, String profile, String name, int stages)
            throws InterruptedException {
        when(clusterService.requireProfile("c1")).thenReturn(profile);
        PlatformComponentOperation removed = new PlatformComponentOperation();
        removed.setId(9L);
        removed.setComponentCode(code);
        removed.setStatus("SUCCESS");
        removed.setToVersion("old-version");
        when(mapper.selectLatestSuccess("c1", code)).thenReturn(removed);
        // 工作线程重新读取时必须看到本次 RUNNING，不能一直返回上轮的成功卸载记录。
        currentOperations.set(List.of(removed));
        removed.setAction("UNINSTALL");
        removed.setValuesSnapshot("{\"__platform\":{\"imageSource\":\"OFFICIAL\"},\"" + name
                + "\":{\"confirmRelease\":\"old\",\"uninstallRevision\":\"old\"}}");
        when(clusterService.requireName("c1")).thenReturn("cluster-test");
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        when(client.applyComponent(eq("c1"), eq(code), eq("INSTALL"), any())).thenReturn(
                stages == 2 ? monitoringSuccess(name, name) : monitoringSuccess(name));

        // 使用真实表单准备逻辑，尤其要确保两阶段发布没有被卸载计划的去重逻辑合并。
        submitAndWait(service(new ComponentRecipeCatalog(), "test-token"), reinstallRequest(code));
        ArgumentCaptor<List<ReleaseInstallSpecDTO>> sent = ArgumentCaptor.captor();
        verify(client).applyComponent(eq("c1"), eq(code), eq("INSTALL"), sent.capture());
        assertThat(sent.getValue()).hasSize(stages).allSatisfy(spec -> {
            assertThat(spec.getReleaseName()).isEqualTo(name);
            assertThat(spec.getValues()).doesNotContainKeys("confirmRelease", "uninstallRevision");
        });
        ArgumentCaptor<PlatformComponentOperation> record = ArgumentCaptor.captor();
        verify(mapper).insert(record.capture());
        assertThat(record.getValue().getFromVersion()).isNull();
        assertThat(record.getValue().getValuesSnapshot()).contains("\"imageSource\":\"PLATFORM\"");
        completedOperation("SUCCESS");
    }

    private static ComponentApplyRequest reinstallRequest(String code) {
        Map<String, Object> values = "csi-driver-nfs".equals(code) ? Map.of(
                "storageClass.parameters.server", "nfs.test", "storageClass.parameters.share", "/share") : Map.of();
        ComponentApplyRequest request = new ComponentApplyRequest("c1", code, "INSTALL", null, values);
        switch (code) {
            case "tekton" -> request.setTektonProfile("basic");
            case "otel-operator" -> request.setOtel(baseOtel());
            case "prometheus-operator" -> {
                request.setThanosReceiveUrl("https://receive.test/api/v1/receive");
                request.setAlertWebhookUrl("http://gateway:8090/api/alert/webhook");
            }
            default -> { /* 其余表单无需专属字段。 */ }
        }
        return request;
    }

    /** 已经确认的卸载在排队后也要重查平台配置。画布不必先生成 PipelineRun。 */
    @Test
    void tektonStopsIfAPipelineIsSavedInQueue() throws InterruptedException {
        PlatformComponentOperation installation = ownedRelease("tekton", "BUSINESS", "0.81.2");
        installation.setReleaseNames("[\"platform-tekton-operator\"]");
        when(mapper.selectTektonConsumer("c1")).thenReturn(null, null, "流水线 ns/new-draft");
        ComponentInstallService service = service();
        ComponentUninstallPreview preview = service.uninstallPreflight(new ComponentUninstallPreview.Query("c1", "tekton"));
        assertThat(preview.blockReason()).isNull();
        submitAndWait(service, new ComponentApplyRequest("c1", "tekton", "UNINSTALL", null,
                Map.of("confirmRelease", preview.confirmRelease(), "uninstallRevision", preview.revision())));

        assertThat(completedOperation("CANCELED").getMessage()).contains("ns/new-draft");
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    private static ComponentStatusDTO absentOtel() {
        ComponentStatusDTO status = new ComponentStatusDTO();
        status.setCode("otel-operator");
        status.setState(ClusterComponentService.NOT_INSTALLED);
        return status;
    }

    /** 依赖端必须明确未安装。已装、不健康、未知、缺失都不能绕过证书续期保护。 */
    @ParameterizedTest
    @ValueSource(strings = {"INSTALLED_HEALTHY", "INSTALLED_UNHEALTHY", "UNKNOWN", "missing"})
    void certManagerRequiresAnExplicitlyAbsentOtel(String state) {
        ownedRelease("cert-manager", "BUSINESS", "v1.21.2");
        ComponentStatusDTO otel = absentOtel();
        otel.setState(state);
        when(components.probeDependencies("c1")).thenReturn("missing".equals(state) ? List.of() : List.of(otel));
        ComponentUninstallPreview preview = service().uninstallPreflight(
                new ComponentUninstallPreview.Query("c1", "cert-manager"));
        assertThat(preview.blockReason()).contains("otel-operator");
        assertThat(preview.revision()).isNull();
        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client);
    }

    /** 从用户确认到工作线程取到任务期间出现 OTel，须取消本次卸载。 */
    @Test
    void certManagerStopsWhenOtelAppearsInQueue() throws InterruptedException {
        ownedRelease("cert-manager", "BUSINESS", "v1.21.2");
        when(components.probeDependencies("c1")).thenReturn(List.of(absentOtel()))
                .thenReturn(List.of(absentOtel())).thenReturn(List.of(healthy("otel-operator")));
        ComponentInstallService service = service();
        ComponentUninstallPreview preview = service.uninstallPreflight(
                new ComponentUninstallPreview.Query("c1", "cert-manager"));
        assertThat(preview.blockReason()).isNull();
        submitAndWait(service, new ComponentApplyRequest("c1", "cert-manager", "UNINSTALL", null,
                Map.of("confirmRelease", preview.confirmRelease(), "uninstallRevision", preview.revision())));

        assertThat(completedOperation("CANCELED").getMessage()).contains("otel-operator");
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    /** 管理集群中的保留组件不能借卸载动作跳过升级资格或镜像检查。 */
    @ParameterizedTest
    @ValueSource(strings = {"istio", "calico", "gpu-operator",
            "prometheus-operator", "otel-operator", "seaweedfs", "harbor"})
    void uninstallIsRejectedForOrdinaryComponents(String code) {
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", code, "UNINSTALL", null, Map.of());

        assertThatThrownBy(() -> service().apply(request, "admin")).hasMessageContaining("该组件不支持此操作");
        verify(mapper, never()).insert(any());
        Mockito.verifyNoInteractions(client, authorization);
    }

    /** 同一服务先提交 SeaweedFS 再提交普通 Chart，两个异步任务的 Secret 和快照必须相互隔离。 */
    @Test
    void twoDifferentComponentsDoNotSharePreparedState() throws InterruptedException {
        ComponentInstallService service = service();
        when(clusterService.requireProfile("c2")).thenReturn("BUSINESS");
        when(client.applyComponent(any(), any(), any(), any())).thenReturn(successResult());
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(call -> {
            waiting.countDown();
            if (!resume.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("未收到继续执行信号");
            }
            return null;
        }).doNothing().when(authorization).checkBearer(any(), eq(false));
        ExecutorService executor = (ExecutorService) ReflectionTestUtils.getField(service, "executor");
        assertThat(executor).isNotNull();
        try {
            service.apply(seaweedRequest(true), "operator-a");
            assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            // 第一批在权限检查处等待，确认后提交的普通组件可以独立完成。
            service.apply(new ComponentApplyRequest("c2", "metrics-server", "INSTALL", null, Map.of()), "operator-b");
            verify(client, timeout(5000)).applyComponent(eq("c2"), eq("metrics-server"), eq("INSTALL"), any());
        } finally {
            resume.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        verify(client).applyComponent(eq("c1"), eq("seaweedfs"), eq("INSTALL"), any());
        verify(client).applySeaweedAdminSecret(eq("c1"), anyString(), eq("platform-seaweedfs-admin"));
        verify(client).ensureSeaweedS3Config("c1");
        Mockito.verifyNoMoreInteractions(client);
        ArgumentCaptor<PlatformComponentOperation> records = ArgumentCaptor.captor();
        verify(mapper, Mockito.times(2)).insert(records.capture());
        assertThat(records.getAllValues().getFirst().getValuesSnapshot()).contains("\"adminEnabled\":true");
        assertThat(records.getAllValues().getLast().getValuesSnapshot()).doesNotContain("seaweed");
    }

    /** 由 Spring 用实际组件编码分发。交错处理两个集群时，后一份表单不能替换先前操作的地址和凭据。 */
    @Test
    void springRoutesPrometheusAndKeepsTheTwoClusterRequestsIsolated() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "platform.alert.webhook.gateway-urls",
                    "https://a.example/api/alert/webhook,https://b.example/api/alert/webhook",
                    "platform.alert.webhook.token", "Bearer test-webhook")));
            ComponentRecipeCatalog catalog = new ComponentRecipeCatalog();
            // 用真实 Spring 容器按 Bean 名注入全量处理器，确保两种集群画像都能找到对应实现。
            registerInstallDependencies(context, catalog);
            context.register(ComponentInstallService.class);
            context.scan("com.coding.platformapi.components.install");
            context.refresh();
            assertThat(context.getBeansOfType(ComponentInstallHandler.class).keySet())
                    .containsExactlyInAnyOrderElementsOf(catalog.codes());
            assertThat(context.getBean(ComponentInstallService.class)).isNotNull();

            ComponentRecipe management = catalog.recipeOf("prometheus-operator", "MANAGEMENT");
            ComponentRecipe business = catalog.recipeOf("prometheus-operator", "BUSINESS");
            ComponentInstallHandler handler = context.getBean("prometheus-operator", ComponentInstallHandler.class);
            ThanosInstallRequest storage = new ThanosInstallRequest("monitor", "origin", "store:9000", "archive", true);
            ComponentApplyRequest first = new ComponentApplyRequest("m", "prometheus-operator", "INSTALL", null,
                    Map.of(), "https://a.example/api/alert/webhook", null, storage);
            ComponentApplyRequest second = new ComponentApplyRequest("b", "prometheus-operator", "INSTALL", null,
                    Map.of(), "https://b.example/api/alert/webhook", "https://receive", null);

            // 两次提交先后解析，再反序执行，覆盖同一个单例处理器持有多个未完成任务的情况。
            InstallHistory empty = new InstallHistory(null, null, Map.of());
            Prepared firstPlan = handler.prepareInputs(new InstallForm(first, "admin", management,
                    ComponentAction.INSTALL, empty,
                    Map.of(ValueTemplate.THANOS_RECEIVE_URL, management.thanosReceiveDefault()), null));
            Prepared secondPlan = handler.prepareInputs(new InstallForm(second, "admin", business,
                    ComponentAction.INSTALL, empty,
                    Map.of(ValueTemplate.THANOS_RECEIVE_URL, second.getThanosReceiveUrl()), null));
            storage.setBucket("changed-after-submit");
            secondPlan.beforeInstall(business.releases());
            secondPlan.afterInstall(new InstallTask(2L, "b", "prometheus-operator",
                    ComponentAction.INSTALL, business.releases()));
            firstPlan.beforeInstall(management.releases());
            firstPlan.afterInstall(new InstallTask(1L, "m", "prometheus-operator",
                    ComponentAction.INSTALL, management.releases()));

            InOrder order = Mockito.inOrder(client);
            order.verify(client).applyPlatformAlerting("b", "monitor",
                    "https://b.example/api/alert/webhook?clusterId=b", "test-webhook");
            order.verify(client).applyThanosObjstore("m", "monitor", "origin", "store:9000", "archive", true,
                    "monitor", "platform-thanos-objstore");
            order.verify(client).applyPlatformAlerting("m", "monitor",
                    "https://a.example/api/alert/webhook?clusterId=m", "test-webhook");
            Mockito.verifyNoMoreInteractions(client);
        }
    }

    /** 组件安装以外的依赖由测试提供，保留处理器和入口的真实装配。 */
    private void registerInstallDependencies(AnnotationConfigApplicationContext context,
                                             ComponentRecipeCatalog catalog) {
        context.getBeanFactory().registerSingleton("mapper", mapper);
        context.getBeanFactory().registerSingleton("clusterRows", clusterRows);
        context.register(ComponentOperationGuard.class, ComponentUninstallService.class);
        context.getBeanFactory().registerSingleton("client", client);
        context.getBeanFactory().registerSingleton("catalog", catalog);
        context.getBeanFactory().registerSingleton("clusterService", clusterService);
        context.getBeanFactory().registerSingleton("components", components);
        context.getBeanFactory().registerSingleton("harborRegistry", harborRegistry);
        context.getBeanFactory().registerSingleton("objectStorage", objectStorage);
        context.getBeanFactory().registerSingleton("tenantService", tenantService);
        context.getBeanFactory().registerSingleton("imageRegistry", imageRegistry);
        context.getBeanFactory().registerSingleton("k8s", k8s);
        context.getBeanFactory().registerSingleton("ingressPorts", ingressPorts);
        context.getBeanFactory().registerSingleton("nodePorts", nodePorts);
        context.getBeanFactory().registerSingleton("ingressListeners", ingressListeners);
        context.getBeanFactory().registerSingleton("authorization", authorization);
        context.getBeanFactory().registerSingleton("storageClasses", storageClasses);
    }

    private static ComponentInstallResultDTO monitoringSuccess(String... names) {
        ComponentInstallResultDTO result = new ComponentInstallResultDTO();
        result.setSuccess(true);
        result.setReleases(Arrays.stream(names).map(name -> {
            ReleaseStatusDTO release = new ReleaseStatusDTO();
            release.setReleaseName(name);
            release.setStatus("SUCCESS");
            return release;
        }).toList());
        return result;
    }

    /** 用真实配方目录驱动用例，新增配方也必须明确指定预期处理器。 */
    private static Set<String> recipeCodes() {
        return new ComponentRecipeCatalog().codes();
    }

    /** 用实际处理器类型核对注册名，防止不同组件之间误换。 */
    @ParameterizedTest(name = "{0} 应分发到对应的表单处理器")
    @MethodSource("recipeCodes")
    void springSelectsTheExpectedHandlerForEveryRecipe(String code) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            registerInstallDependencies(context, new ComponentRecipeCatalog());
            // 只模拟外部依赖，处理器由 Spring 扫描生产包注册。
            context.scan(ComponentInstallHandler.class.getPackageName());
            context.refresh();
            ComponentInstallHandler handler = context.getBean(code, ComponentInstallHandler.class);
            switch (code) {
                case "calico" -> assertThat(handler).isInstanceOf(CalicoInstallHandler.class);
                case "csi-driver-nfs" -> assertThat(handler).isInstanceOf(CsiNfsInstallHandler.class);
                case "gpu-operator" -> assertThat(handler).isInstanceOf(GpuInstallHandler.class);
                case "harbor" -> assertThat(handler).isInstanceOf(HarborInstallHandler.class);
                case "istio" -> assertThat(handler).isInstanceOf(IstioInstallHandler.class);
                case "longhorn" -> assertThat(handler).isInstanceOf(LonghornInstallHandler.class);
                case "otel-operator" -> assertThat(handler).isInstanceOf(OtelInstallHandler.class);
                case "prometheus-operator" -> assertThat(handler).isInstanceOf(PrometheusInstallHandler.class);
                case "seaweedfs" -> assertThat(handler).isInstanceOf(SeaweedInstallHandler.class);
                case "tekton" -> assertThat(handler).isInstanceOf(TektonInstallHandler.class);
                case "metrics-server" -> assertThat(handler.uninstallPlan(
                        new ComponentRecipeCatalog().recipeOf(code, "BUSINESS"))).isNotNull();
                case "cert-manager" -> assertThat(handler).isInstanceOf(CertManagerInstallHandler.class);
                default -> throw new AssertionError("未核对新配方的处理器：" + code);
            }
        }
    }

    /** R01-F06 投递被拒后保留原异常，释放并发锁且禁止下发。 */
    @Test
    void rejectedSubmissionClosesPendingOperationWithoutDispatch() {
        ComponentInstallService service = service();
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ExecutorService executor = (ExecutorService) ReflectionTestUtils.getField(service, "executor");
        assertThat(executor).isNotNull();
        // 关闭本用例独占的执行器，确定性触发拒绝，不依赖线程调度或资源耗尽。
        executor.shutdown();
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of());

        assertThatThrownBy(() -> service.apply(request, "admin")).isInstanceOf(RejectedExecutionException.class);

        ArgumentCaptor<PlatformComponentOperation> saved = ArgumentCaptor.captor();
        verify(mapper).insert(saved.capture());
        assertThat(saved.getValue().getStatus()).isEqualTo("PENDING");
        verify(mapper).updateById(ArgumentMatchers.argThat(op -> "FAILED".equals(op.getStatus())
                && op.getId().equals(1L) && op.getFinishedAt() != null));
        Mockito.verifyNoInteractions(authorization, client);
    }

    /** 写凭证后的未知异常可能含 Secret 内容，不进入操作摘要和日志。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unknownInstallFailureIsNotStoredOrLogged(CapturedOutput output) throws InterruptedException {
        doThrow(new IllegalStateException("private-install")).when(client)
                .applySeaweedAdminSecret("c1", "platform-storage", "platform-seaweedfs-admin");
        submitAndWait(service(), seaweedRequest(true));
        PlatformComponentOperation done = completedOperation("FAILED");
        assertThat(done.getMessage()).contains("失败").doesNotContain("private-install");
        assertThat(done.getLogTail()).isNull();
        assertThat(output.getAll()).doesNotContain("private-install");
        verify(client, never()).applyComponent(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void harborFileFailuresIdentifyFieldButHidePath(boolean key, @TempDir Path dir, CapturedOutput output)
            throws Exception {
        Path certificate = dir.resolve("private-cert-path");
        if (key) {
            Files.writeString(certificate, "fixture-cert");
        }
        HarborInstallHandler handler = new HarborInstallHandler(null, null, null, null, null, "default",
                certificate.toString(), dir.resolve("private-key-path").toString());
        HarborInstallRequest request = new HarborInstallRequest();
        request.setHttps(true);
        assertThatThrownBy(() -> handler.applyHarborDefaults(request)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining(key ? "私钥" : "证书").hasMessageNotContaining("private-");
        assertThat(output.getAll()).doesNotContain("private-cert-path", "private-key-path");
    }

    /** 四个集群已占满名额时，另一个集群的 OTel 必须在创建桶和记录之前被拒绝。 */
    @Test
    void capacityIsSharedAcrossClustersAndCheckedBeforeTempoProvisioning() throws Exception {
        when(clusterService.requireProfile(anyString())).thenReturn("BUSINESS");
        when(clusterService.requireProfile("c1")).thenReturn("MANAGEMENT");
        when(clusterService.requireName("c1")).thenReturn("coding-cluster");
        when(components.status("c1")).thenReturn(List.of(healthy("cert-manager")));
        prepareTempoBucket();
        when(objectStorage.listBuckets("c1", "tenant-a")).thenReturn(List.of());
        CountDownLatch started = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        when(client.applyComponent(any(), any(), any(), any())).thenAnswer(call -> {
            started.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return successResult();
        });
        ComponentInstallService installs = service();
        ExecutorService workers = (ExecutorService) ReflectionTestUtils.getField(installs, "executor");
        assertThat(workers).isNotNull();
        try {
            for (int i = 0; i < 4; i++) {
                installs.apply(new ComponentApplyRequest("busy-" + i, "metrics-server", "INSTALL", null, Map.of()),
                        "admin");
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            ComponentApplyRequest request = new ComponentApplyRequest("c1", "otel-operator", "INSTALL", null, Map.of());
            OtelInstallRequest otel = baseOtel();
            otel.setTempoStorage(new TempoStorageConfig());
            request.setOtel(otel);
            assertThatThrownBy(() -> installs.apply(request, "admin"))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("繁忙");
            verify(objectStorage, never()).createBucket(any(), any());
            verify(objectStorage, never()).issueCredential(any(), any());
            verify(mapper, Mockito.times(4)).insert(any());

            // 复用外部 GPU 没有后台安装任务，不占用安装名额。
            GpuOperatorPreflightDTO preflight = gpuPreflight();
            preflight.setPluginState("EXTERNAL");
            preflight.setReportedGpuNodes(1);
            assertThat(installs.apply(new ComponentApplyRequest("c1", "gpu-operator", "REUSE", null, Map.of()),
                    "admin")).isEqualTo(1L);
        } finally {
            release.countDown();
            workers.shutdown();
            assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        verify(client, Mockito.times(4)).applyComponent(any(), eq("metrics-server"), any(), any());
    }

    /** 入库失败后可以继续接收新任务，不能慢慢耗尽安装名额。 */
    @Test
    void pendingWriteFailureReleasesCapacityForRetry() throws Exception {
        ComponentInstallService installs = service();
        when(clusterService.requireProfile("c1")).thenReturn("BUSINESS");
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of());
        doThrow(new IllegalStateException("insert failed")).when(mapper).insert(any());
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> installs.apply(request, "admin")).hasMessage("insert failed");
        }
        doAnswer(call -> {
            call.getArgument(0, PlatformComponentOperation.class).setId(1L);
            return 1;
        }).when(mapper).insert(any());
        when(client.applyComponent(any(), any(), any(), any())).thenReturn(successResult());
        submitAndWait(installs, request);
        completedOperation("SUCCESS");
    }

    /** Spring 配置的一份名额从入库前开始计数。停机时已受理的请求仍能投递并完成记账。 */
    @Test
    void shutdownDuringInsertLetsTheAdmittedInstallFinishAndRejectsNewWork() throws Exception {
        when(clusterService.requireProfile(anyString())).thenReturn("BUSINESS");
        when(client.applyComponent(any(), any(), any(), any())).thenReturn(successResult());
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        doAnswer(call -> {
            PlatformComponentOperation operation = call.getArgument(0);
            if ("c1".equals(operation.getClusterId())) {
                writing.countDown();
                assertThat(resume.await(6, TimeUnit.SECONDS)).isTrue();
            }
            operation.setId(1L);
            return 1;
        }).when(mapper).insert(any());
        ComponentApplyRequest first = new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of());
        ComponentApplyRequest other = new ComponentApplyRequest("c2", "metrics-server", "INSTALL", null, Map.of());
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
             ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test",
                    Map.of("platform.components.install.max-concurrent", 1)));
            registerInstallDependencies(context, new ComponentRecipeCatalog());
            context.register(ComponentInstallService.class);
            context.scan("com.coding.platformapi.components.install");
            context.refresh();
            ComponentInstallService installs = context.getBean(ComponentInstallService.class);
            Future<Long> accepted = callers.submit(() -> installs.apply(first, "admin"));
            try {
                assertThat(writing.await(3, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> installs.apply(other, "admin"))
                        .isInstanceOf(CloudPlatformException.class).hasMessageContaining("繁忙");
                // 模拟容器结束等待，已登记的准备阶段要继续执行，不能因关闭执行器留下 PENDING。
                assertThat(callers.submit(() -> stopWithInterrupt(installs)).get(2, TimeUnit.SECONDS)).isTrue();
            } finally {
                resume.countDown();
            }
            assertThat(accepted.get(3, TimeUnit.SECONDS)).isEqualTo(1L);
            installs.shutdown();
            completedOperation("SUCCESS");
            assertThatThrownBy(() -> installs.apply(other, "admin"))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("繁忙");
            verify(mapper).insert(any());
            verify(client).applyComponent(eq("c1"), eq("metrics-server"), any(), any());
        }
    }

    private static boolean stopWithInterrupt(ComponentInstallService installs) {
        Thread.currentThread().interrupt();
        installs.shutdown();
        return Thread.currentThread().isInterrupted();
    }

    /** 工作线程在集群调用中失败后也要归还名额，新的安装能继续下发。 */
    @Test
    void failedWorkerReleasesTheOnlySlotForAnotherInstall() throws Exception {
        when(clusterService.requireProfile(anyString())).thenReturn("BUSINESS");
        AtomicReference<Thread> worker = new AtomicReference<>();
        CountDownLatch dispatched = new CountDownLatch(1);
        when(client.applyComponent(any(), any(), any(), any())).thenAnswer(call -> {
            worker.set(Thread.currentThread());
            dispatched.countDown();
            throw new IllegalStateException("r15-private-install");
        }).thenReturn(successResult());
        ComponentInstallService installs = service();
        installs.configureCapacity(1);
        try {
            installs.apply(new ComponentApplyRequest("c1", "metrics-server", "INSTALL", null, Map.of()), "admin");
            assertThat(dispatched.await(3, TimeUnit.SECONDS)).isTrue();
            // 等第一份任务完成失败记账并退出，避免下一次申请和 finally 释放名额竞态。
            worker.get().join(3000);
            assertThat(worker.get().isAlive()).isFalse();
            completedOperation("FAILED");
            installs.apply(new ComponentApplyRequest("c2", "metrics-server", "INSTALL", null, Map.of()), "admin");
        } finally {
            installs.shutdown();
        }
        verify(client).applyComponent(eq("c2"), eq("metrics-server"), any(), any());
        verify(mapper).updateById(ArgumentMatchers.argThat(operation -> "SUCCESS".equals(operation.getStatus())));
    }
}

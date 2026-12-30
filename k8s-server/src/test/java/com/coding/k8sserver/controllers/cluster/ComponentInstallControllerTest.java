package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.HarborSecretsRequestDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import com.coding.k8sserver.components.IstioMonitors;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientTimeoutException;
import io.fabric8.kubernetes.client.V1ApiextensionAPIGroupDSL;
import io.fabric8.kubernetes.client.VersionInfo;
import io.fabric8.kubernetes.client.dsl.ApiextensionsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.ServiceResource;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.assertj.core.api.Assertions;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ChartImageCatalogService;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.install.CalicoLifecycle;
import com.coding.k8sserver.components.install.CertManagerLifecycle;
import com.coding.k8sserver.components.install.CsiNfsLifecycle;
import com.coding.k8sserver.components.install.ComponentLifecycle;
import com.coding.k8sserver.components.install.ComponentReleaseInstaller;
import com.coding.k8sserver.components.install.GpuOperatorLifecycle;
import com.coding.k8sserver.components.install.HarborLifecycle;
import com.coding.k8sserver.components.install.IstioLifecycle;
import com.coding.k8sserver.components.install.LonghornLifecycle;
import com.coding.k8sserver.components.install.MetricsServerLifecycle;
import com.coding.k8sserver.components.install.OtelLifecycle;
import com.coding.k8sserver.components.install.PrometheusLifecycle;
import com.coding.k8sserver.components.install.SeaweedLifecycle;
import com.coding.k8sserver.components.install.TektonLifecycle;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.APIResourceBuilder;
import io.fabric8.kubernetes.api.model.APIResourceListBuilder;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuOperatorPreflight;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证不同组件安装顺序下的前置条件。 */
class ComponentInstallControllerTest {

    static final String LONGHORN_FLAG =
            "/apis/longhorn.io/v1beta2/namespaces/longhorn-system/settings/deleting-confirmation-flag";

    @ParameterizedTest
    @CsvSource({"istio,istio-gateway,external-gateway", "prometheus-operator,prometheus-operator,platform-kps"})
    void bothInstallOrdersCheckTheGatewayMonitor(String component, String chart, String release) {
        HelmRunner helm = mock(HelmRunner.class);
        HelmResult ok = new HelmResult(true, 0, "ok");
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean())).thenReturn(ok);
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenReturn(ok);
        KubernetesClient kube = mock(KubernetesClient.class, Mockito.RETURNS_DEEP_STUBS);
        NonNamespaceOperation ns = mock(NonNamespaceOperation.class);
        MixedOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deployments =
                kube.apps().deployments();
        Mockito.doReturn(ns).when(deployments).inNamespace("istio-system");
        RollableScalableResource deployment = mock(RollableScalableResource.class);
        Mockito.doReturn(deployment).when(ns).withName("external-gateway");
        when(deployment.get()).thenReturn(null);
        ComponentInstallRequestDTO req = request(null, release);
        req.setComponentCode(component);
        req.getReleases().get(0).setChartCode(chart);
        req.getReleases().get(0).setNamespace("istio".equals(component) ? "istio-system" : "monitor");

        ComponentInstallResultDTO result = controller(helm, kube).apply(req).getData();
        Mockito.verify(deployment).get();
        assertThat(result.isSuccess()).isEqualTo(!"istio".equals(component));
    }

    @Test
    void theEndpointIsPlatformBoundary() {
        assertThat(controller(mock(HelmRunner.class)).accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
    }

    @Test
    void itRendersThenAppliesAndReportsSuccess() {
        HelmRunner helm = mock(HelmRunner.class);
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean()))
                .thenReturn(new HelmResult(true, 0, "rendered"));
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString()))
                .thenReturn(new HelmResult(true, 0, "dry-ok"));
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap()))
                .thenReturn(new HelmResult(true, 0, "deployed"));

        ComponentInstallResultDTO r = controller(helm).apply(request()).getData();

        assertThat(r.isSuccess()).isTrue();
        assertThat(r.getReleases()).hasSize(1);
        assertThat(r.getReleases().get(0).getStatus()).isEqualTo("SUCCESS");
    }

    @Test
    void reportsOfflineNodesInBothTheOperationAndRelease() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get("/api/v1/nodes", Map.of("apiVersion", "v1", "kind", "NodeList", "items", List.of(Map.of(
                    "metadata", Map.of("name", "gpu-node1", "uid", "wsl"),
                    "status", Map.of("conditions", List.of(Map.of("type", "Ready", "status", "Unknown",
                            "reason", "NodeStatusUnknown")))))));
            HelmRunner helm = mock(HelmRunner.class);
            when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean()))
                    .thenReturn(new HelmResult(true, 0, "apiVersion: apps/v1\nkind: DaemonSet\nmetadata: {name: exporter}\n"));
            when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString()))
                    .thenReturn(new HelmResult(true, 0, ""));
            when(helm.applyComponent(anyString(), any(), any(), anyString(), anyString(), anyMap(), any(HelmRunner.ComponentWait.class)))
                    .thenReturn(new HelmResult(true, 0, "节点 gpu-node1 已离线"));
            ComponentInstallResultDTO result = controller(helm, api.client).apply(request()).getData();
            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getMessage()).contains("gpu-node1");
            assertThat(result.getReleases().getFirst().getMessage()).contains("gpu-node1");
        }
    }

    @Test
    void revocationBetweenReleasesKeepsCompletedResultsAndSkipsAllPendingOnes() {
        HelmRunner helm = mock(HelmRunner.class);
        HelmResult ok = new HelmResult(true, 0, "ok");
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean())).thenReturn(ok);
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenReturn(ok);
        ComponentAuthorization auth = mock(ComponentAuthorization.class);
        Mockito.doNothing().doThrow(new ComponentAuthorization.Denied("当前账号已无权管理集群组件"))
                .when(auth).checkCurrent(false);
        ComponentInstallRequestDTO req = request(null, "one");
        req.setReleases(List.of(req.getReleases().getFirst(), request(null, "two").getReleases().getFirst(),
                request(null, "three").getReleases().getFirst()));
        ComponentInstallResultDTO result =
                controller(helm, mock(ManifestApplier.class), kubeClient("1", "35"), auth).apply(req).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("two 未执行", "已无权");
        assertThat(result.getReleases()).extracting(r -> r.getReleaseName()).containsExactly("one", "two", "three");
        assertThat(result.getReleases()).extracting(r -> r.getStatus()).containsExactly("SUCCESS", "SKIPPED", "SKIPPED");
        Mockito.verify(helm).renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean());
        Mockito.verify(helm).apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
    }

    @Test
    void aFailedAuthorizationLookupCannotRunHelmOrExposeInternalErrors() {
        HelmRunner helm = mock(HelmRunner.class);
        ComponentAuthorization auth = mock(ComponentAuthorization.class);
        Mockito.doThrow(new IllegalStateException("query diagnostic")).when(auth).checkCurrent(false);
        ComponentInstallResultDTO r =
                controller(helm, mock(ManifestApplier.class), kubeClient("1", "35"), auth).apply(request()).getData();
        assertThat(r.getReleases().getFirst().getStatus()).isEqualTo("SKIPPED");
        assertThat(r.getMessage()).contains("无法核实").doesNotContain("query diagnostic", "已无权");
        Mockito.verifyNoInteractions(helm);
    }

    @Test
    void aRenderFailureStopsBeforeTouchingTheCluster() {
        HelmRunner helm = mock(HelmRunner.class);
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean()))
                .thenReturn(new HelmResult(false, 1, "values path not found"));

        ComponentInstallResultDTO r = controller(helm).apply(request()).getData();

        assertThat(r.isSuccess()).isFalse();
        assertThat(r.getMessage()).contains("预检");
        Mockito.verify(helm, Mockito.never())
                .apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
    }

    private static final String CALICO_CONFIG = "/apis/projectcalico.org/v3/kubecontrollersconfigurations/default";
    private static final String CALICO_INSTALLATION = "/apis/operator.tigera.io/v1/installations/default";

    private static Map<String, Object> calicoConfig(String mode) {
        return Map.of("apiVersion", "projectcalico.org/v3", "kind", "KubeControllersConfiguration",
                "metadata", Map.of("name", "default", "resourceVersion", "37"),
                "spec", Map.of("controllers", Map.of("namespace", Map.of(), "node", Map.of(
                        "syncLabels", "Enabled", "hostEndpoint", Map.of("autoCreate", mode,
                                "createDefaultHostEndpoint", "Enabled")))));
    }

    private static ComponentInstallRequestDTO calicoRequest(String action) {
        ComponentInstallRequestDTO request = request(null, "platform-tigera-operator");
        request.setAction(action);
        request.setComponentCode("calico");
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        spec.setNamespace("tigera-operator");
        spec.setChartCode("tigera-operator");
        spec.setChartVersion("v3.33.0");
        spec.setValues(Map.of("installation", Map.of("enabled", true)));
        return request;
    }

    private static HelmRunner calicoHelm(Runnable onApply, boolean success) {
        HelmRunner helm = mock(HelmRunner.class);
        HelmResult ok = new HelmResult(true, 0, "ok");
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean())).thenReturn(ok);
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
            onApply.run();
            return success ? ok : new HelmResult(false, 1, "Helm failed");
        });
        return helm;
    }

    private static void platformCalico(KubernetesApiFixture api) {
        api.get(CALICO_INSTALLATION, Map.of("apiVersion", "operator.tigera.io/v1", "kind", "Installation",
                "metadata", Map.of("name", "default", "annotations", Map.of(
                        "meta.helm.sh/release-name", "platform-tigera-operator",
                        "meta.helm.sh/release-namespace", "tigera-operator"))));
    }

    @Test
    void optingOutOnInstallPreservesTheCalicoDefault() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            HelmRunner helm = calicoHelm(() -> api.get(CALICO_CONFIG, calicoConfig("Disabled")), true);
            ComponentInstallRequestDTO request = calicoRequest("INSTALL");
            request.getReleases().getFirst().setCalicoHostEndpointAutoCreate(false);
            ComponentInstallResultDTO result = controller(helm, api.client).apply(request).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
            assertThat(api.written("PATCH", CALICO_CONFIG)).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void calicoEditReadsLiveModeAndPatchesOnlyTheExplicitSwitch(boolean enable) throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            platformCalico(api);
            ComponentInstallController controller = controller(calicoHelm(() -> {}, true), api.client);
            String desired = enable ? "Enabled" : "Disabled";
            api.get(CALICO_CONFIG, calicoConfig(enable ? "Disabled" : "Enabled"));
            CalicoHostEndpointStatusDTO live = controller.calicoHostEndpoint("c1").getData();
            assertThat(live.enabled()).isEqualTo(!enable);
            assertThat(live.editable()).isTrue();
            assertThat(live.resourceVersion()).isEqualTo("37");
            api.write("PATCH", CALICO_CONFIG, 200, calicoConfig(desired));
            ComponentInstallRequestDTO request = calicoRequest("UPGRADE");
            ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
            spec.setCalicoHostEndpointAutoCreate(enable);
            spec.setCalicoHostEndpointResourceVersion(live.resourceVersion());
            ComponentInstallResultDTO result = controller.apply(request).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
            String written = api.written("PATCH", CALICO_CONFIG);
            assertThat(written).as("Helm 成功后按本次选择更新 HostEndpoint").isNotNull();
            Map patch = JsonMapper.builder().build().readValue(written, Map.class);
            assertThat(patch).isEqualTo(Map.of("metadata", Map.of("resourceVersion", "37"),
                    "spec", Map.of("controllers", Map.of("node", Map.of("hostEndpoint", Map.of("autoCreate", desired))))));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"stale", "missing-version", "external", "legacy",
            "missing-config", "custom-template", "no-default"})
    void calicoRejectsUnsafeEditsBeforeApplyingTheOperator(String scenario) throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            if (!"external".equals(scenario)) {
                platformCalico(api);
            }
            HelmRunner helm = calicoHelm(() -> {}, true);
            ComponentInstallController controller = controller(helm, api.client);
            boolean legacy = "legacy".equals(scenario);
            Map<String, Object> config = calicoConfig("Enabled");
            if ("custom-template".equals(scenario) || "no-default".equals(scenario)) {
                Map<String, ? extends Object> mode = "custom-template".equals(scenario)
                        ? Map.of("autoCreate", "Enabled", "templates", List.of(Map.of("nodeSelector", "all()")))
                        : Map.of("autoCreate", "Enabled", "createDefaultHostEndpoint", "Disabled");
                config = Map.of("apiVersion", "projectcalico.org/v3", "kind", "KubeControllersConfiguration",
                        "metadata", config.get("metadata"),
                        "spec", Map.of("controllers", Map.of("node", Map.of("hostEndpoint", mode))));
            }
            if (!"missing-config".equals(scenario)) {
                api.get(legacy ? CALICO_CONFIG.replace("projectcalico.org/v3", "crd.projectcalico.org/v1")
                        : CALICO_CONFIG, config);
            }
            CalicoHostEndpointStatusDTO live = controller.calicoHostEndpoint("c1").getData();
            if ("missing-config".equals(scenario)) {
                assertThat(live.enabled()).isNull();
            }
            else {
                assertThat(live.enabled()).isTrue();
            }
            assertThat(live.editable()).isEqualTo("stale".equals(scenario) || "missing-version".equals(scenario));
            ComponentInstallRequestDTO request = calicoRequest("UPGRADE");
            ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
            spec.setCalicoHostEndpointAutoCreate(false);
            if (!"missing-version".equals(scenario)) {
                spec.setCalicoHostEndpointResourceVersion("stale".equals(scenario) ? "36" : "37");
            }
            ComponentInstallResultDTO result = controller.apply(request).getData();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains(live.editable() ? "刷新" : live.reason());
            assertThat(api.written("PATCH", CALICO_CONFIG)).isNull();
            Mockito.verify(helm, Mockito.never())
                    .apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
        }
    }

    @Test
    void aMissingHostEndpointSectionDefaultsToOffOnAnExistingNodeController() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            platformCalico(api);
            HashMap<String, Object> config = new HashMap<>(calicoConfig("Enabled"));
            config.put("spec", Map.of("controllers", Map.of("node", Map.of("syncLabels", "Enabled"))));
            api.get(CALICO_CONFIG, config);
            CalicoHostEndpointStatusDTO live =
                    controller(mock(HelmRunner.class), api.client).calicoHostEndpoint("c1").getData();
            assertThat(live.enabled()).isFalse();
            assertThat(live.editable()).isTrue();
        }
    }

    @Test
    void aFreshCalicoInstallPatchesOnlyHostEndpointDefaultsAfterHelm() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            HelmRunner helm = calicoHelm(() -> api.get(CALICO_CONFIG, calicoConfig("Disabled")), true);
            api.write("PATCH", CALICO_CONFIG, 200, calicoConfig("Enabled"));
            ComponentInstallResultDTO result = controller(helm, api.client).apply(calicoRequest("INSTALL")).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
            String written = api.written("PATCH", CALICO_CONFIG);
            assertThat(written).as("首次安装成功后写入 HostEndpoint 默认设置").isNotNull();
            Map patch = JsonMapper.builder().build().readValue(written, Map.class);
            assertThat(patch).isEqualTo(Map.of("metadata", Map.of("resourceVersion", "37"),
                    "spec", Map.of("controllers", Map.of("node", Map.of("hostEndpoint", Map.of(
                            "autoCreate", "Enabled", "createDefaultHostEndpoint", "Enabled"))))));
            assertThat(api.posted("/apis/projectcalico.org/v3/kubecontrollersconfigurations")).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "upgrade", "existing-config", "existing-installation", "already-enabled", "helm-failure"})
    void calicoDoesNotOverrideExistingSettingsOrWriteAfterHelmFailure(String scenario) throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            if ("existing-config".equals(scenario)) {
                api.get(CALICO_CONFIG, calicoConfig("Disabled"));
            }
            if ("existing-installation".equals(scenario)) {
                api.get(CALICO_INSTALLATION, Map.of(
                        "kind", "Installation", "apiVersion", "operator.tigera.io/v1", "metadata", Map.of("name", "default")));
            }
            boolean success = !"helm-failure".equals(scenario);
            HelmRunner helm = calicoHelm(() -> api.get(CALICO_CONFIG,
                    calicoConfig("already-enabled".equals(scenario) ? "Enabled" : "Disabled")), success);
            ComponentInstallRequestDTO request = calicoRequest("upgrade".equals(scenario) ? "UPGRADE" : "INSTALL");
            ComponentInstallResultDTO result = controller(helm, api.client).apply(request).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isEqualTo(success);
            assertThat(api.written("PATCH", CALICO_CONFIG)).isNull();
        }
    }

    @Test
    void calicoReportsAConflictWithoutOverwritingConcurrentChanges() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            HelmRunner helm = calicoHelm(() -> api.get(CALICO_CONFIG, calicoConfig("Disabled")), true);
            api.write("PATCH", CALICO_CONFIG, 409, Map.of("kind", "Status", "apiVersion", "v1",
                    "code", 409, "reason", "Conflict", "message", "configuration changed"));
            ComponentInstallResultDTO result = controller(helm, api.client).apply(calicoRequest("INSTALL")).getData();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains("Calico 已安装", "HostEndpoint", "配置已变化", "刷新")
                    .doesNotContain("configuration changed");
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void calicoTimesOutWithoutSeedingAnIncompleteControllersConfiguration() {
        KubernetesClient kube = mock(KubernetesClient.class);
        MixedOperation resources = mock(MixedOperation.class);
        Resource config = mock(Resource.class);
        when(kube.genericKubernetesResources(any(CustomResourceDefinitionContext.class)))
                .thenReturn(resources);
        when(resources.withName("default")).thenReturn(config);
        when(config.waitUntilCondition(any(), ArgumentMatchers.eq(3L),
                ArgumentMatchers.eq(TimeUnit.MINUTES)))
                .thenThrow(mock(KubernetesClientTimeoutException.class));
        ComponentInstallResultDTO result =
                controller(calicoHelm(() -> {}, true), kube).apply(calicoRequest("INSTALL")).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("Calico 已安装", "HostEndpoint 初始化超时", "calico-kube-controllers");
        Mockito.verify(config, Mockito.never()).create();
    }

    @Test
    void aServerSideApplyReleaseSkipsHelmAndWaitsForItsCrds() {
        // 超大 chart（Calico CRD，渲染后 3.5MB）不能建 Helm release：Secret 1MiB 上限。
        // 这条 release 走 server-side apply（ManifestApplier，不用 kubectl），并且要等 CRD Established 再装下一条
        // （否则 operator release 里的 Installation 还是 no matches for kind）
        HelmRunner helm = mock(HelmRunner.class);
        ManifestApplier manifests = mock(ManifestApplier.class);
        when(helm.renderFull(anyString(), any(), any(), anyString(), anyString(), any()))
                .thenReturn(new HelmResult(true, 0, CRD_MANIFEST));
        when(manifests.applyServerSide(anyString(), anyString(), any()))
                .thenReturn(new HelmResult(true, 0, "1 个对象已写入（server-side apply）"));
        when(manifests.waitCrdsEstablished(anyString(), any()))
                .thenReturn(new HelmResult(true, 0, "condition met"));

        ComponentInstallResultDTO r = controller(helm, manifests, kubeClient("1", "37"))
                .apply(request("SERVER_SIDE_APPLY", "platform-calico-crds")).getData();

        assertThat(r.isSuccess()).isTrue();
        assertThat(r.getReleases().get(0).getStatus()).isEqualTo("SUCCESS");
        Mockito.verify(helm, Mockito.never())
                .apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> crds =
                ArgumentCaptor.forClass(List.class);
        Mockito.verify(manifests).waitCrdsEstablished(anyString(), crds.capture());
        assertThat(crds.getValue()).containsExactly("installations.operator.tigera.io");
        // 清单里缺 namespace 的命名空间级对象落到 release 的命名空间，而不是静默进 default
        Mockito.verify(manifests).applyServerSide(anyString(), anyString(),
                ArgumentMatchers.eq(request("SERVER_SIDE_APPLY", "platform-calico-crds")
                        .getReleases().get(0).getNamespace()));
    }

    @Test
    void theDirectApplyRenderUsesTheClustersRealKubeVersionAndApiVersions() {
        // helm template 默认 capabilities（≈1.35）会把 MutatingAdmissionPolicy 渲染成 v1beta1；
        // 1.37 只认 v1（2026-10-22 实测：no matches for kind ... in version
        // "admissionregistration.k8s.io/v1beta1"）。必须按集群探测器渲染。
        HelmRunner helm = mock(HelmRunner.class);
        ManifestApplier manifests = mock(ManifestApplier.class);
        when(helm.renderFull(anyString(), any(), any(), anyString(), anyString(), any()))
                .thenReturn(new HelmResult(true, 0, CRD_MANIFEST));
        when(manifests.applyServerSide(anyString(), anyString(), any())).thenReturn(new HelmResult(true, 0, "applied"));
        when(manifests.waitCrdsEstablished(anyString(), any())).thenReturn(new HelmResult(true, 0, "ok"));

        controller(helm, manifests, kubeClient("1", "37+"))
                .apply(request("SERVER_SIDE_APPLY", "platform-calico-crds"));

        Mockito.verify(helm).renderFull(
                anyString(), any(), any(), anyString(),
                ArgumentMatchers.eq("1.37"),
                ArgumentMatchers.eq(
                        List.of("admissionregistration.k8s.io/v1/MutatingAdmissionPolicy")));
    }

    @Test
    void aServerSideApplyFailureStopsTheFollowingHelmRelease() {
        HelmRunner helm = mock(HelmRunner.class);
        ManifestApplier manifests = mock(ManifestApplier.class);
        when(helm.renderFull(anyString(), any(), any(), anyString(), anyString(), any()))
                .thenReturn(new HelmResult(true, 0, CRD_MANIFEST));
        when(manifests.applyServerSide(anyString(), anyString(), any()))
                .thenReturn(new HelmResult(false, 1, "no matches"));

        ComponentInstallRequestDTO req = request("SERVER_SIDE_APPLY", "platform-calico-crds");
        ReleaseInstallSpecDTO second = new ReleaseInstallSpecDTO();
        second.setReleaseName("platform-tigera-operator");
        second.setNamespace("tigera-operator");
        second.setChartCode("tigera-operator");
        second.setChartVersion("v3.33.0");
        second.setValues(Map.of());
        req.setReleases(List.of(req.getReleases().get(0), second));

        ComponentInstallResultDTO r = controller(helm, manifests, kubeClient("1", "35")).apply(req).getData();

        assertThat(r.isSuccess()).isFalse();
        assertThat(r.getReleases()).hasSize(1);
        Mockito.verify(helm, Mockito.never())
                .apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
    }

    private static final String CRD_MANIFEST = """
            apiVersion: apiextensions.k8s.io/v1
            kind: CustomResourceDefinition
            metadata:
              name: installations.operator.tigera.io
            ---
            apiVersion: operator.tigera.io/v1
            kind: Installation
            metadata:
              name: default
            """;

    @Test
    void theHarborAdminPasswordEndpointReturnsOnlyThePassword() {
        // Harbor 的组件命名空间（harbor）不在租户分配表里：走通用 GET /secrets（命名空间域，
        // 要求显式 tenantId + 分配关系）会被边界拒成「管理员代操作需显式指定 tenantId」。
        // 平台侧读自己组件的口令，只能走这扇 PLATFORM 小门，而且只回口令这一个键。
        String encoded = Base64.getEncoder().encodeToString(
                "s3cret".getBytes(StandardCharsets.UTF_8));
        Secret secret = new SecretBuilder()
                .addToData("HARBOR_ADMIN_PASSWORD", encoded)
                .addToData("secretKey", encoded)
                .build();

        assertThat(controller(mock(HelmRunner.class), kubeWithHarborSecret(secret))
                .harborAdminPassword(harborSecrets()).getData()).isEqualTo("s3cret");
    }

    @Test
    void aMissingHarborSecretYieldsNoPasswordRatherThanAnError() {
        assertThat(controller(mock(HelmRunner.class), kubeWithHarborSecret(null))
                .harborAdminPassword(harborSecrets()).getData()).isNull();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static KubernetesClient kubeWithHarborSecret(
            Secret secret) {
        KubernetesClient client = kubeClient("1", "35");
        MixedOperation secrets =
                mock(MixedOperation.class);
        NonNamespaceOperation namespaceOp =
                mock(NonNamespaceOperation.class);
        Resource named =
                mock(Resource.class);
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("harbor")).thenReturn(namespaceOp);
        when(namespaceOp.withName("platform-harbor-secrets")).thenReturn(named);
        when(named.get()).thenReturn(secret);
        return client;
    }

    private static HarborSecretsRequestDTO harborSecrets() {
        HarborSecretsRequestDTO req =
                new HarborSecretsRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("harbor");
        req.setSecretName("platform-harbor-secrets");
        return req;
    }

    /** 模拟集群发现：k8s 1.3x 只提供 MutatingAdmissionPolicy 的 v1 */
    private static KubernetesClient kubeClient(String major, String minor) {
        KubernetesClient client =
                mock(KubernetesClient.class);
        VersionInfo version =
                mock(VersionInfo.class);
        when(version.getMajor()).thenReturn(major);
        when(version.getMinor()).thenReturn(minor);
        when(client.getKubernetesVersion()).thenReturn(version);
        when(client.getApiResources("admissionregistration.k8s.io/v1")).thenReturn(
                new APIResourceListBuilder()
                        .withResources(List.of(new APIResourceBuilder()
                                .withName("mutatingadmissionpolicies").build()))
                        .build());
        when(client.getApiResources("admissionregistration.k8s.io/v1beta1")).thenReturn(
                new APIResourceListBuilder().build());
        when(client.getApiResources("admissionregistration.k8s.io/v1alpha1")).thenReturn(
                new APIResourceListBuilder().build());
        return client;
    }

    private static ComponentInstallController controller(HelmRunner helm) {
        return controller(helm, kubeClient("1", "35"));
    }

    static ComponentInstallController controller(
            HelmRunner helm, KubernetesClient kube) {
        return controller(helm, mock(ManifestApplier.class), kube);
    }

    private static ComponentInstallController controller(
            HelmRunner helm, ManifestApplier manifests, KubernetesClient kube) {
        return controller(helm, manifests, kube, mock(ComponentAuthorization.class));
    }

    static ComponentInstallController controller(HelmRunner helm, ManifestApplier manifests,
            KubernetesClient kube, ComponentAuthorization auth) {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        when(factory.adminKubeconfig("c1")).thenReturn("apiVersion: v1\nkind: Config\n");
        when(factory.getAdminClient("c1")).thenReturn(kube);
        return controller(helm, manifests, auth, factory);
    }

    static ComponentInstallController controller(HelmRunner helm, ManifestApplier manifests,
                                                 ComponentAuthorization auth, KubernetesClientFactory factory) {
        ChartBundle bundle = mock(ChartBundle.class);
        when(bundle.chartDir(anyString(), anyString())).thenReturn(Path.of("/tmp/chart"));
        when(bundle.chartDir("tigera-operator", "v3.33.0"))
                .thenReturn(Path.of("src/main/resources/charts/components/tigera-operator/v3.33.0/chart"));
        CalicoLifecycle calico = new CalicoLifecycle(factory);
        LonghornLifecycle longhorn = new LonghornLifecycle(factory);
        PrometheusLifecycle prometheus = new PrometheusLifecycle(factory);
        SeaweedLifecycle seaweed = new SeaweedLifecycle(factory);
        HarborLifecycle harbor = new HarborLifecycle(factory);
        IstioLifecycle istio = new IstioLifecycle(factory);
        OtelLifecycle otel = new OtelLifecycle(factory);
        // 端点和发布流程复用相同实例，校验真实组件分发行为。
        Map<String, ComponentLifecycle> lifecycles = Map.ofEntries(
                Map.entry("calico", calico), Map.entry("longhorn", longhorn),
                Map.entry("prometheus-operator", prometheus), Map.entry("seaweedfs", seaweed),
                Map.entry("harbor", harbor), Map.entry("istio", istio), Map.entry("otel-operator", otel),
                Map.entry("gpu-operator", new GpuOperatorLifecycle(factory)),
                Map.entry("tekton", new TektonLifecycle(factory)),
                Map.entry("metrics-server", new MetricsServerLifecycle(factory)),
                Map.entry("cert-manager", new CertManagerLifecycle(factory)),
                Map.entry("csi-driver-nfs", new CsiNfsLifecycle(factory)));
        ComponentReleaseInstaller installer = new ComponentReleaseInstaller(helm, manifests, bundle, factory,
                auth, lifecycles);
        return new ComponentInstallController(installer, mock(ResourceAccessResolver.class),
                mock(ChartImageCatalogService.class), calico, longhorn, prometheus, seaweed, harbor, istio, otel);
    }

    /** 外部网关排在安装批次末尾，443 冲突也必须在第一条发布执行前返回。 */
    @Test
    void istioGatewayConflictStopsTheWholeBatchBeforeHelm() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get("/apis/apiextensions.k8s.io/v1/customresourcedefinitions/" + ExternalGatewayObjects.CRD_NAME,
                    Map.of("kind", "CustomResourceDefinition", "apiVersion", "apiextensions.k8s.io/v1",
                            "metadata", Map.of("name", ExternalGatewayObjects.CRD_NAME)));
            GatewayListenerDTO harbor = new GatewayListenerDTO();
            harbor.setName("harbor-https");
            harbor.setHostname("harbor.example.org");
            harbor.setTlsSecret("harbor-tls");
            harbor.setProtocol("HTTPS");
            harbor.setPort(443);
            GenericKubernetesResource gateway = ExternalGatewayObjects.build("istio-system", "external-gateway",
                    "external-gateway", List.of(harbor));
            gateway.getMetadata().setUid("gateway-id");
            gateway.getMetadata().setResourceVersion("1");
            api.get("/apis/gateway.networking.k8s.io/v1/namespaces/istio-system/gateways/external-gateway", gateway);

            ComponentInstallRequestDTO batch = request(null, "istio-base");
            batch.setComponentCode("istio");
            ReleaseInstallSpecDTO first = batch.getReleases().getFirst();
            first.setChartCode("istio-base");
            first.setNamespace("istio-system");
            ReleaseInstallSpecDTO last = request(null, "external-gateway").getReleases().getFirst();
            last.setChartCode("istio-gateway");
            last.setNamespace("istio-system");
            last.setGatewayListeners(List.of());
            last.setValues(Map.of("service", Map.of("ports", List.of(Map.of("port", 443, "targetPort", 8443)))));
            batch.setReleases(List.of(first, last));

            HelmRunner helm = mock(HelmRunner.class);
            ComponentInstallController endpoint = controller(helm, api.client);
            Assertions.assertThatThrownBy(() -> endpoint.apply(batch)).hasMessageContaining("Harbor").hasMessageContaining("443");
            Mockito.verifyNoInteractions(helm);
        }
    }

    /** 验证 Istio 和 Harbor 的入口更新不会相互覆盖监听器。 */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void istioAndHarborPreserveEachOthersListenersAndCertificateSettings() {
        KubernetesClient kube = mock(KubernetesClient.class);
        MixedOperation services = mock(MixedOperation.class);
        NonNamespaceOperation scopedServices = mock(NonNamespaceOperation.class);
        ServiceResource service = mock(ServiceResource.class);
        when(kube.services()).thenReturn(services);
        when(services.inNamespace("istio-system")).thenReturn(scopedServices);
        when(scopedServices.withName("external-gateway")).thenReturn(service);
        when(service.get())
                .thenReturn(new ServiceBuilder().withNewSpec().addNewPort().withPort(443).endPort().endSpec().build());
        ApiextensionsAPIGroupDSL ext = mock(ApiextensionsAPIGroupDSL.class);
        V1ApiextensionAPIGroupDSL v1 = mock(V1ApiextensionAPIGroupDSL.class);
        NonNamespaceOperation crds = mock(NonNamespaceOperation.class);
        Resource crd = mock(Resource.class);
        when(kube.apiextensions()).thenReturn(ext);
        when(ext.v1()).thenReturn(v1);
        when(v1.customResourceDefinitions()).thenReturn(crds);
        when(crds.withName(ExternalGatewayObjects.CRD_NAME)).thenReturn(crd);
        when(crd.get()).thenReturn(new CustomResourceDefinition());
        NonNamespaceOperation ns = mock(NonNamespaceOperation.class);
        MixedOperation gateways = mock(MixedOperation.class);
        when(kube.genericKubernetesResources(ExternalGatewayObjects.CRD)).thenReturn(gateways);
        when(gateways.inNamespace("istio-system")).thenReturn(ns);
        Resource resource = mock(Resource.class, Mockito.RETURNS_SELF);
        when(ns.withName("external-gateway")).thenReturn(resource);
        when(ns.resource(any(GenericKubernetesResource.class))).thenReturn(resource);
        ComponentInstallController controller = controller(mock(HelmRunner.class), kube);
        GatewayListenerDTO http = new GatewayListenerDTO();
        http.setName("http");
        http.setProtocol("HTTP");
        http.setPort(80);
        Map<String, String> labels = Map.of("ingress.platform.coding/ports", "true");
        GenericKubernetesResource gateway = ExternalGatewayObjects.buildWithSpecs("istio-system", "external-gateway", "external-gateway",
                ExternalGatewayObjects.listenerSpecs(List.of(http)), labels);
        AppGatewayHttps.Settings settings = new AppGatewayHttps.Settings("old.example.org", "old-tls");
        gateway.getMetadata().setUid("gateway-id");
        gateway.getMetadata().setResourceVersion("1");
        ExternalGatewayObjects.setApplicationHttps(gateway, settings);
        when(resource.get()).thenReturn(gateway);

        ExternalGatewayRequestDTO request = new ExternalGatewayRequestDTO();
        request.setClusterId("c1");
        request.setNamespace("istio-system");
        request.setName("external-gateway");
        request.setServiceName("external-gateway");
        GatewayListenerDTO harbor = new GatewayListenerDTO();
        harbor.setName("harbor-https");
        harbor.setHostname("harbor.example.org");
        harbor.setTlsSecret("harbor-tls");
        harbor.setProtocol("HTTPS");
        harbor.setPort(443);
        request.setListeners(List.of(harbor));
        request.setMerge(true);
        assertThat(controller.externalGateway(request).getData()).isTrue();
        ArgumentCaptor<GenericKubernetesResource> captor = ArgumentCaptor.forClass(GenericKubernetesResource.class);
        Mockito.verify(ns).resource(captor.capture());
        GenericKubernetesResource merged = captor.getValue();
        assertThat(ExternalGatewayObjects.configuredHttps(merged)).isEqualTo(settings);
        assertThat(ExternalGatewayObjects.allowedListenerLabelsOf(merged)).isEqualTo(labels);
        assertThat(merged.getAdditionalProperties().get("spec").toString()).contains("http", "harbor-https");

        when(resource.get()).thenReturn(merged);
        request.setIstioHttps(new AppGatewayHttps.Settings("new.example.org", "new-tls"));
        Assertions.assertThatThrownBy(() -> controller.externalGateway(request))
                .hasMessageContaining("只有 Istio 组件");
        request.setMerge(false);
        request.setAllowedListenerLabels(labels);
        http.setName("replacement");
        request.setListeners(List.of(http));
        assertThat(controller.externalGateway(request).getData()).isTrue();
        Mockito.verify(ns, Mockito.times(2)).resource(captor.capture());
        GenericKubernetesResource reapplied = captor.getValue();
        assertThat(ExternalGatewayObjects.configuredHttps(reapplied)).isEqualTo(request.getIstioHttps());
        Map<?, ?> spec = (Map<?, ?>) reapplied.getAdditionalProperties().get("spec");
        assertThat(spec.get("listeners")).isEqualTo(ExternalGatewayObjects.listenerSpecs(List.of(harbor, http)));
    }

    @Test
    void tektonOnlyBootstrapsCrdsOnceAndKeepsTheConfigDuringUpdates() {
        for (String action : List.of("INSTALL", "EDIT", "UPGRADE")) {
            ComponentInstallRequestDTO req = request(null, "platform-tekton-operator");
            req.setComponentCode("tekton");
            req.setAction(action);
            ReleaseInstallSpecDTO bootstrap = req.getReleases().getFirst();
            ReleaseInstallSpecDTO complete = request(null, "platform-tekton-operator").getReleases().getFirst();
            for (ReleaseInstallSpecDTO spec : List.of(bootstrap, complete)) {
                spec.setChartCode("tekton-operator");
                spec.setNamespace("tekton-operator");
            }
            complete.setValues(Map.of("extraObjects", List.of(Map.of("kind", "TektonConfig"))));
            req.setReleases(List.of(bootstrap, complete));
            HelmRunner helm = mock(HelmRunner.class);
            HelmResult ok = new HelmResult(true, 0, "");
            boolean installed = !"INSTALL".equals(action);
            when(helm.hasSuccessfulRevision(anyString(), anyString(), anyString())).thenReturn(installed);
            when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean())).thenReturn(ok);
            when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
            ArrayList<Boolean> withConfig = new ArrayList<Boolean>();
            when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
                withConfig.add(Files.readString(call.getArgument(2)).contains("TektonConfig"));
                return ok;
            });
            assertThat(controller(helm).apply(req).getData().isSuccess()).isTrue();
            assertThat(withConfig).containsExactlyElementsOf(installed ? List.of(true) : List.of(false, true));
        }
    }

    @Test
    void otelBootstrapRunsOnlyForNewInstallAndNeverPrunesCollectorsBeforeTempo() {
        for (String action : List.of("INSTALL", "EDIT", "UPGRADE")) {
            boolean installed = !"INSTALL".equals(action);
            boolean failTempo = "EDIT".equals(action);
            HelmRunner helm = mock(HelmRunner.class);
            HelmResult ok = new HelmResult(true, 0, "");
            ComponentInstallRequestDTO req = request(null, "platform-otel-operator");
            req.setComponentCode("otel-operator");
            req.setAction(action);
            ReleaseInstallSpecDTO bootstrap = req.getReleases().getFirst();
            ReleaseInstallSpecDTO complete = request(null, "platform-otel-operator").getReleases().getFirst();
            for (ReleaseInstallSpecDTO spec : List.of(bootstrap, complete)) {
                spec.setChartCode("otel-operator");
                spec.setNamespace("opentelemetry-operator-system");
            }
            complete.setValues(Map.of("extraObjects", List.of(Map.of("kind", "OpenTelemetryCollector"))));
            ReleaseInstallSpecDTO tempo = request(null, "platform-tempo").getReleases().getFirst();
            tempo.setChartCode("tempo");
            req.setReleases(List.of(bootstrap, tempo, complete));
            when(helm.hasSuccessfulRevision(anyString(), anyString(), anyString())).thenReturn(installed);
            when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean())).thenReturn(ok);
            when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
            ArrayList<String> applied = new ArrayList<String>();
            when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
                String name = call.getArgument(3);
                applied.add(name);
                return failTempo && name.equals("platform-tempo") ? new HelmResult(false, 1, "failed") : ok;
            });
            ComponentInstallResultDTO result = controller(helm).apply(req).getData();
            if (failTempo) {
                assertThat(result.isSuccess()).isFalse();
                assertThat(applied).containsExactly("platform-tempo");
            } else if (installed) {
                assertThat(result.isSuccess()).isTrue();
                assertThat(applied).containsExactly("platform-tempo", "platform-otel-operator");
            } else {
                assertThat(result.isSuccess()).isTrue();
                assertThat(applied).containsExactly("platform-otel-operator", "platform-tempo", "platform-otel-operator");
            }
        }
    }

    /** 管理集群同一批里的 Thanos 不能重复执行 KPS 的 Istio 联动。告警只记在对应 release 上。 */
    @Test
    void onlyMainPrometheusChartReconcilesIstioBeforeThanos() {
        HelmRunner helm = successfulHelm();
        ComponentAuthorization auth = mock(ComponentAuthorization.class);
        KubernetesClient kube = mock(KubernetesClient.class);
        List<Path> usedFiles = new ArrayList<>();
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString()))
                .thenReturn(new HelmResult(false, 1, "dry-run warning"), new HelmResult(true, 0, ""));
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
            Path file = call.getArgument(2);
            assertThat(file).isRegularFile();
            usedFiles.add(file);
            return new HelmResult(true, 0, "deployed");
        });
        List<String> events = new ArrayList<>();
        Mockito.doAnswer(call -> {
            events.add("check");
            return null;
        }).when(auth).checkCurrent(false);
        try (MockedStatic<IstioMonitors> monitors = Mockito.mockStatic(IstioMonitors.class)) {
            monitors.when(() -> IstioMonitors.reconcile(kube, false)).thenAnswer(call -> {
                events.add("monitor");
                assertThat(usedFiles).hasSize(1);
                return "monitors updated";
            });
            ComponentInstallResultDTO result = controller(helm, mock(ManifestApplier.class), kube, auth)
                    .apply(monitoringRequest()).getData();

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getMessage()).isNull();
            assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getReleaseName)
                    .containsExactly("platform-kps", "platform-thanos");
            assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus)
                    .containsExactly("SUCCESS", "SUCCESS");
            assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getMessage)
                    .first().asString().contains("服务端预检警告（不阻断）", "monitors updated")
                    .doesNotContain("dry-run warning");
            assertThat(result.getReleases().getLast().getMessage()).isNull();
            monitors.verify(() -> IstioMonitors.reconcile(kube, false));
            monitors.verifyNoMoreInteractions();
        }
        assertThat(events).containsExactly("check", "monitor", "check");
        assertThat(usedFiles).hasSize(2).doesNotHaveDuplicates();
        usedFiles.forEach(file -> assertThat(file).doesNotExist());
        Mockito.verify(helm).renderComponent(anyString(), any(), any(), ArgumentMatchers.eq("platform-kps"),
                ArgumentMatchers.eq("monitor"), ArgumentMatchers.eq(true));
    }

    /** Helm 已成功但联动失败时，当前项仍要失败，不能开始下一项或把下一项误记为撤权。 */
    @Test
    void prometheusMonitorFailureStopsBeforeThanosAndCleansValues() throws Exception {
        HelmRunner helm = successfulHelm();
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get("/apis/apps/v1/namespaces/istio-system/deployments/external-gateway", Map.of(
                    "apiVersion", "apps/v1", "kind", "Deployment",
                    "metadata", Map.of("name", "external-gateway",
                            "annotations", Map.of("meta.helm.sh/release-name", "external-gateway"))));
            // 网关归平台所有，但安装后缺少监控 CRD，触发真实的联动异常路径。
            ComponentInstallResultDTO result = controller(helm, api.client).apply(monitoringRequest()).getData();

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getReleases()).hasSize(1);
            ReleaseStatusDTO failed = result.getReleases().getFirst();
            assertThat(failed.getStatus()).isEqualTo("FAILED");
            assertThat(failed.getReleaseName()).isEqualTo("platform-kps");
            assertThat(result.getMessage()).isEqualTo(failed.getMessage())
                    .contains("Istio 监控规则配置失败", "PodMonitor", "ServiceMonitor");
            ArgumentCaptor<Path> file = ArgumentCaptor.forClass(Path.class);
            Mockito.verify(helm).apply(anyString(), any(), file.capture(), anyString(), anyString(), anyMap());
            assertThat(file.getValue()).doesNotExist();
        }
    }

    /** Helm 失败、组件编码缺省或其他组件使用同一 Chart 时，都不能触发 Prometheus 联动。 */
    @ParameterizedTest
    @CsvSource({"prometheus-operator,false", "another-component,true", ",true"})
    void failedOrUnrelatedHelmReleasesDoNotRunPrometheusHooks(String component, boolean success) {
        HelmRunner helm = successfulHelm();
        ComponentInstallRequestDTO request = monitoringRequest();
        request.setComponentCode(component);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap()))
                .thenReturn(new HelmResult(success, success ? 0 : 1, "helm result"));
        try (MockedStatic<IstioMonitors> monitors = Mockito.mockStatic(IstioMonitors.class)) {
            ComponentInstallResultDTO result = controller(helm).apply(request).getData();

            assertThat(result.isSuccess()).isEqualTo(success);
            assertThat(result.getReleases()).hasSize(success ? 2 : 1);
            assertThat(result.getReleases().getFirst().getStatus()).isEqualTo(success ? "SUCCESS" : "FAILED");
            monitors.verifyNoInteractions();
        }
    }

    /** CRD 写入后未就绪时不可继续下一条 Helm 安装。 */
    @Test
    void crdTimeoutStopsTheBatchAndKeepsTheWaitFailure() {
        HelmRunner helm = mock(HelmRunner.class);
        ManifestApplier manifests = mock(ManifestApplier.class);
        when(helm.renderFull(anyString(), any(), any(), anyString(), anyString(), any()))
                .thenReturn(new HelmResult(true, 0, CRD_MANIFEST));
        when(manifests.applyServerSide(anyString(), anyString(), any())).thenReturn(new HelmResult(true, 0, "ok"));
        when(manifests.waitCrdsEstablished(anyString(), any())).thenReturn(new HelmResult(false, 1, "deadline"));
        ComponentInstallRequestDTO request = request("SERVER_SIDE_APPLY", "platform-calico-crds");
        request.setReleases(List.of(request.getReleases().getFirst(), request().getReleases().getFirst()));

        ComponentInstallResultDTO result = controller(helm, manifests, kubeClient("1", "37")).apply(request).getData();

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus).containsExactly("FAILED");
        assertThat(result.getMessage()).contains("CRD 已写入", "Established").doesNotContain("deadline");
        Mockito.verify(helm, Mockito.never()).dryRunServer(anyString(), any(), any(), anyString(), anyString());
        ArgumentCaptor<Path> file = ArgumentCaptor.forClass(Path.class);
        Mockito.verify(helm).renderFull(anyString(), any(), file.capture(), anyString(), anyString(), any());
        assertThat(file.getValue()).doesNotExist();
    }

    /** 成功版本已存在时省略引导项，但引导项和完整发布仍要分别复核权限。 */
    @Test
    void skippingBootstrapProducesNoStatusButStillChecksPermission() {
        HelmRunner helm = successfulHelm();
        when(helm.hasSuccessfulRevision(anyString(), anyString(), anyString())).thenReturn(true);
        ComponentInstallRequestDTO request = request(null, "platform-tekton-operator");
        request.setComponentCode("tekton");
        ReleaseInstallSpecDTO bootstrap = request.getReleases().getFirst();
        bootstrap.setChartCode("tekton-operator");
        ReleaseInstallSpecDTO complete = request(null, "platform-tekton-operator").getReleases().getFirst();
        complete.setChartCode("tekton-operator");
        complete.setValues(Map.of("extraObjects", List.of()));
        request.setReleases(List.of(bootstrap, complete));
        ComponentAuthorization auth = mock(ComponentAuthorization.class);

        ComponentInstallResultDTO result = controller(helm, mock(ManifestApplier.class), kubeClient("1", "37"), auth)
                .apply(request).getData();

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus).containsExactly("SUCCESS");
        InOrder order = Mockito.inOrder(auth, helm);
        order.verify(auth).checkCurrent(false);
        order.verify(helm).hasSuccessfulRevision(anyString(), anyString(), anyString());
        order.verify(auth).checkCurrent(false);
        order.verify(helm).apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
    }

    /** 用实际的组件编码、Chart 和命名空间模拟管理集群的两个 release。 */
    private static ComponentInstallRequestDTO monitoringRequest() {
        ComponentInstallRequestDTO request = request(null, "platform-kps");
        request.setAction("UPGRADE");
        request.setComponentCode("prometheus-operator");
        ReleaseInstallSpecDTO kps = request.getReleases().getFirst();
        kps.setChartCode("prometheus-operator");
        kps.setNamespace("monitor");
        ReleaseInstallSpecDTO thanos = request(null, "platform-thanos").getReleases().getFirst();
        thanos.setChartCode("thanos");
        thanos.setNamespace("monitor");
        request.setReleases(List.of(kps, thanos));
        return request;
    }

    /** 从 Spring 装配的真实入口验证平台边界、集群检查、逐项授权和监控联动均未旁路。 */
    @Test
    void springWiresTheInstallerAndRunsPrometheusOnlyAfterClusterAccess() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            HelmRunner helm = successfulHelm();
            ComponentAuthorization auth = mock(ComponentAuthorization.class);
            ResourceAccessResolver access = mock(ResourceAccessResolver.class);
            KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
            KubernetesClient kube = mock(KubernetesClient.class);
            when(factory.adminKubeconfig("c1")).thenReturn("test");
            when(factory.getAdminClient("c1")).thenReturn(kube);
            ChartBundle charts = mock(ChartBundle.class);
            when(charts.chartDir(anyString(), anyString())).thenReturn(Path.of("chart"));
            // 外部依赖已由测试构造，只让 Spring 负责安装入口、编排器和组件处理器的装配。
            context.getBeanFactory().registerSingleton("helm", helm);
            context.getBeanFactory().registerSingleton("manifests", mock(ManifestApplier.class));
            context.getBeanFactory().registerSingleton("charts", charts);
            context.getBeanFactory().registerSingleton("clientFactory", factory);
            context.getBeanFactory().registerSingleton("access", access);
            context.getBeanFactory().registerSingleton("authorization", auth);
            context.getBeanFactory().registerSingleton("images", mock(ChartImageCatalogService.class));
            // 只显式注册端点，安装器和全部生命周期都必须能从统一安装包发现。
            context.register(ComponentInstallController.class);
            context.scan(ComponentLifecycle.class.getPackageName());
            context.refresh();
            // Spring 按组件编码装配，固定清单防止拼写错误被普通 Chart 的兼容分支掩盖。
            assertThat(context.getBeansOfType(ComponentLifecycle.class)).containsOnlyKeys(lifecycleCodes());
            ComponentInstallController endpoint = context.getBean(ComponentInstallController.class);
            assertThat(endpoint.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
            ComponentInstallRequestDTO request = monitoringRequest();
            request.setReleases(List.of(request.getReleases().getFirst()));

            // 校验集群失败时，不能先读管理凭据或运行 Helm。
            Mockito.doThrow(new IllegalStateException("denied")).doNothing().when(access).assertClusterAccess("c1");
            Assertions.assertThatThrownBy(() -> endpoint.apply(request)).hasMessage("denied");
            Mockito.verifyNoInteractions(factory, auth, helm);
            try (MockedStatic<IstioMonitors> monitors = Mockito.mockStatic(IstioMonitors.class)) {
                monitors.when(() -> IstioMonitors.reconcile(kube, false)).thenReturn("rules checked");
                ComponentInstallResultDTO result = endpoint.apply(request).getData();
                assertThat(result.isSuccess()).isTrue();
                assertThat(result.getReleases().getFirst().getMessage()).isEqualTo("rules checked");
            }
            InOrder order = Mockito.inOrder(access, factory, auth, helm);
            order.verify(access, Mockito.times(2)).assertClusterAccess("c1");
            order.verify(factory).adminKubeconfig("c1");
            order.verify(auth).checkCurrent(false);
            order.verify(helm).apply(ArgumentMatchers.eq("test"), any(), any(), ArgumentMatchers.eq("platform-kps"),
                    ArgumentMatchers.eq("monitor"), anyMap());
        }
    }

    /** API 应补齐缺省动作并自行处理复用。执行面不能把缺失、未知或只在 API 生效的动作交给 Helm。 */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "uninstall", "UNINSTALL ", "UpGrade", "DELETE", "REUSE"})
    void invalidActionStopsBeforeReleasePreparation(String action) {
        ComponentInstallRequestDTO request = request();
        request.setAction(action);
        HelmRunner helm = successfulHelm();
        ManifestApplier manifests = mock(ManifestApplier.class);
        ComponentAuthorization auth = mock(ComponentAuthorization.class);
        KubernetesClient kube = mock(KubernetesClient.class);
        ComponentInstallController endpoint = controller(helm, manifests, kube, auth);

        Assertions.assertThatThrownBy(() -> endpoint.apply(request))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("不支持此操作");

        Mockito.verifyNoInteractions(helm, manifests, auth, kube);
    }

    /** 清单发布不经过 Helm 安装分支，同样要在准备清单前拒绝拼错的操作。 */
    @Test
    void invalidActionCannotApplyServerSideManifests() {
        ComponentInstallRequestDTO request = request("SERVER_SIDE_APPLY", "platform-calico-crds");
        request.setComponentCode("calico");
        request.setAction("uninstall");
        request.getReleases().getFirst().setChartCode("projectcalico-crds");
        HelmRunner helm = mock(HelmRunner.class);
        ManifestApplier manifests = mock(ManifestApplier.class);
        KubernetesClient kube = mock(KubernetesClient.class);
        ComponentInstallController endpoint = controller(helm, manifests, kube);

        Assertions.assertThatThrownBy(() -> endpoint.apply(request))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("不支持此操作");

        Mockito.verifyNoInteractions(helm, manifests, kube);
    }

    /** 组件编码不匹配时，必须先拦截受保护的 Chart、发布名及卸载动作。 */
    @ParameterizedTest
    @CsvSource({
            "metrics-server,longhorn,other,INSTALL,Longhorn",
            "metrics-server,other,platform-longhorn,INSTALL,Longhorn",
            "metrics-server,other,other,UNINSTALL,固定发布",
            "cert-manager,other,other,UNINSTALL,固定发布",
            "istio,other,other,UNINSTALL,不支持卸载",
            "metrics-server,gpu-operator,other,INSTALL,GPU Operator",
            "metrics-server,other,platform-gpu-operator,INSTALL,GPU Operator",
            "gpu-operator,metrics-server,other,INSTALL,GPU Operator",
            "longhorn,other,other,INSTALL,Longhorn"
    })
    void reservedReleasesAreProtectedEvenUnderAnotherCode(String component, String chart, String name,
                                                         String action, String reason) {
        HelmRunner helm = mock(HelmRunner.class);
        ComponentAuthorization auth = mock(ComponentAuthorization.class);
        KubernetesClient kube = mock(KubernetesClient.class);
        ComponentInstallController endpoint = controller(helm, mock(ManifestApplier.class), kube, auth);
        ComponentInstallRequestDTO req = request(null, name);
        req.setComponentCode(component);
        req.setAction(action);
        req.getReleases().getFirst().setChartCode(chart);

        Assertions.assertThatThrownBy(() -> endpoint.apply(req)).hasMessageContaining(reason);
        Mockito.verifyNoInteractions(helm, auth, kube);
    }

    /** 首尾发布只有完全符合两阶段契约才允许省略首遍，避免误跳普通 Chart。 */
    @ParameterizedTest
    @CsvSource({
            "tekton,tekton-operator,other,true",
            "otel-operator,otel-operator,other,true",
            "tekton,otel-operator,monitor,true",
            "otel-operator,tekton-operator,monitor,true",
            "tekton,tekton-operator,monitor,false",
            "other,otel-operator,monitor,true"
    })
    void similarReleasesMustNotBeMistakenForBootstrap(String code, String chart, String secondNamespace,
                                                     boolean hasObjects) {
        HelmRunner helm = successfulHelm();
        ComponentInstallRequestDTO req = request(null, "operator");
        req.setComponentCode(code);
        ReleaseInstallSpecDTO first = req.getReleases().getFirst();
        first.setNamespace("monitor");
        first.setChartCode(chart);
        ReleaseInstallSpecDTO second = request(null, "operator").getReleases().getFirst();
        second.setNamespace(secondNamespace);
        second.setChartCode(chart);
        second.setValues(hasObjects ? Map.of("extraObjects", List.of()) : Map.of());
        req.setReleases(List.of(first, second));

        ComponentInstallResultDTO result = controller(helm).apply(req).getData();

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus).containsExactly("SUCCESS", "SUCCESS");
        Mockito.verify(helm, Mockito.never()).hasSuccessfulRevision(anyString(), anyString(), anyString());
        Mockito.verify(helm, Mockito.times(2)).apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
    }

    /** 查询引导历史失败只影响当前项，不能误认为首次安装并继续应用自定义资源。 */
    @ParameterizedTest
    @CsvSource({"tekton,tekton-operator", "otel-operator,otel-operator"})
    void failedHistoryLookupNeverFallsThroughToInstall(String code, String chart) {
        HelmRunner helm = mock(HelmRunner.class);
        when(helm.hasSuccessfulRevision(anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("history unavailable"));
        ComponentInstallRequestDTO req = request(null, "operator");
        req.setComponentCode(code);
        ReleaseInstallSpecDTO first = req.getReleases().getFirst();
        first.setChartCode(chart);
        ReleaseInstallSpecDTO last = request(null, "operator").getReleases().getFirst();
        last.setChartCode(chart);
        last.setValues(Map.of("extraObjects", List.of()));
        req.setReleases(List.of(first, last));

        ComponentInstallResultDTO result = controller(helm).apply(req).getData();

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("失败").doesNotContain("history unavailable");
        assertThat(result.getReleases().getFirst().getMessage()).isEqualTo(result.getMessage());
        assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus).containsExactly("FAILED");
        Mockito.verify(helm).hasSuccessfulRevision(anyString(), anyString(), anyString());
        Mockito.verifyNoMoreInteractions(helm);
    }

    /** 单独预检使用请求中的节点、磁盘和镜像来源，不进入安装或节点标记流程。 */
    @Test
    void longhornPreflightUsesSelectedMirrorAndCleansProbeWithoutInstalling() throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        LonghornPlan plan = new LonghornPlan(List.of("n1"), "/mnt/check-disk", 1, 10);
        LonghornPlan.Probe probe = new LonghornPlan.Probe("c1", plan, "mirror.example", "infra");
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get("/api/v1/namespaces/longhorn-system/secrets", Map.of("items", List.of()));
            api.get("/api/v1/nodes/n1", storageNode(false));
            successfulDiskProbe(api);

            LonghornPlan.Report result = controller(helm, api.client).longhornPreflight(probe).getData();

            assertThat(result.results()).singleElement().satisfies(row -> {
                assertThat(row.node()).isEqualTo("n1");
                assertThat(row.passed()).isTrue();
            });
            // 核对发送给集群的 Pod，避免只验证模拟接口返回的成功状态。
            String pods = "/api/v1/namespaces/kube-system/pods";
            assertThat(api.posted(pods)).contains("mirror.example/infra/docker.io/library/busybox:1.37.0",
                    "/mnt/check-disk", "n1");
            assertThat(api.written("DELETE", pods + "/disk-check")).isNotNull();
            assertThat(api.written("PATCH", "/api/v1/nodes/n1")).isNull();
            Mockito.verifyNoInteractions(helm);
        }
    }

    /** Longhorn 的 dry-run 必须阻断安装，即使普通组件遇到同样的结果只记录警告。 */
    @Test
    void longhornServerDryRunFailurePreventsHelmAndCleansValues() throws Exception {
        HelmRunner helm = successfulHelm();
        ComponentAuthorization auth = mock(ComponentAuthorization.class);
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString()))
                .thenReturn(new HelmResult(false, 1, "blocked"));
        ComponentInstallRequestDTO request = longhornRequest("INSTALL", Map.of("platformLonghorn",
                new LonghornPlan(List.of("n1"), "/mnt/longhorn", 1, 10)));
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            // 模拟一台可用节点和成功的预检 Pod，使测试真正走到服务端预检。
            api.get("/api/v1/namespaces/longhorn-system/secrets", Map.of("items", List.of()));
            api.get("/api/v1/nodes", Map.of("items", List.of()));
            api.get("/api/v1/nodes/n1", storageNode(false));
            successfulDiskProbe(api);

            ComponentInstallResultDTO result = controller(helm, mock(ManifestApplier.class), api.client, auth)
                    .apply(request).getData();

            Mockito.verify(auth).checkCurrent(true);
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains("Longhorn 服务端预检失败").doesNotContain("blocked");
            ArgumentCaptor<Path> file = ArgumentCaptor.forClass(Path.class);
            Mockito.verify(helm).dryRunServer(anyString(), any(), file.capture(), anyString(), anyString());
            assertThat(file.getValue()).doesNotExist();
            Mockito.verify(helm, Mockito.never()).apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
        }
    }

    /** 卸载只使用固定 release，不渲染或安装 Chart，成功输出只写单项明细。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void longhornUninstallStopsWithoutRenderingAndPreservesTheHelmResult(boolean success) throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        when(helm.uninstall(anyString(), ArgumentMatchers.eq(LonghornPlan.RELEASE),
                ArgumentMatchers.eq(LonghornPlan.NS), ArgumentMatchers.eq(Duration.ofMinutes(16))))
                .thenReturn(new HelmResult(success, success ? 0 : 1, "uninstall output"));
        ComponentInstallRequestDTO request = longhornRequest(
                "UNINSTALL", Map.of("confirmRelease", LonghornPlan.RELEASE));
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, true);
            confirmUninstall(controller(helm, api.client), request);

            ComponentInstallResultDTO result = controller(helm, api.client).apply(request).getData();

            assertThat(result.isSuccess()).isEqualTo(success);
            if (success) {
                assertThat(result.getMessage()).isNull();
                assertThat(result.getReleases().getFirst().getMessage()).isEqualTo("uninstall output");
            } else {
                assertThat(result.getMessage()).contains("卸载失败").doesNotContain("uninstall output");
                assertThat(result.getReleases().getFirst().getMessage()).isEqualTo(result.getMessage());
            }
            assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus)
                    .containsExactly(success ? "SUCCESS" : "FAILED");
            Mockito.verify(helm).uninstall(anyString(), ArgumentMatchers.eq(LonghornPlan.RELEASE),
                    ArgumentMatchers.eq(LonghornPlan.NS), ArgumentMatchers.eq(Duration.ofMinutes(16)));
            Mockito.verifyNoMoreInteractions(helm);
            // 原来已开启时，无论 Helm 成败都不改写管理员的设置。
            assertThat(api.written("PUT", LONGHORN_FLAG)).isNull();
        }
    }

    /** Helm 已完成时，节点列表读取失败或个别节点更新失败只能追加清理警告。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void longhornCleanupFailureKeepsSuccessAndReportsPendingLabels(boolean listFailure, CapturedOutput output)
            throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        when(helm.uninstall(anyString(), ArgumentMatchers.eq("platform-longhorn"),
                ArgumentMatchers.eq("longhorn-system"), ArgumentMatchers.eq(Duration.ofMinutes(16))))
                .thenReturn(new HelmResult(true, 0, "uninstall output"));
        ComponentInstallRequestDTO request = longhornRequest("UNINSTALL", Map.of("confirmRelease", LonghornPlan.RELEASE));
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, false);
            confirmUninstall(controller(helm, api.client), request);
            if (listFailure) {
                api.forbid("/api/v1/nodes");
            } else {
                // 第一个节点拒绝修改，第二个仍需清理，第三个已不再由平台管理。
                api.get("/api/v1/nodes", Map.of("items", List.of(
                        storageNode(true), storageNode("n2", true), storageNode("n3", true))));
                api.get("/api/v1/nodes/n1", storageNode(true));
                api.write("PATCH", "/api/v1/nodes/n1", 403, forbiddenCleanup());
                api.get("/api/v1/nodes/n2", storageNode("n2", true));
                api.write("PATCH", "/api/v1/nodes/n2", 200, storageNode("n2", false));
                api.get("/api/v1/nodes/n3", storageNode("n3", false));
            }

            ComponentInstallResultDTO result = controller(helm, api.client).apply(request).getData();

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getMessage()).contains("已卸载", "节点标记").doesNotContain("uninstall output", "private-");
            ReleaseStatusDTO release = result.getReleases().getFirst();
            assertThat(release.getStatus()).isEqualTo("SUCCESS");
            assertThat(release.getMessage()).contains("uninstall output", "节点标记").doesNotContain("private-");
            assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"true\"");
            if (!listFailure) {
                assertThat(api.written("PATCH", "/api/v1/nodes/n1")).isNotNull();
                assertThat(api.written("PATCH", "/api/v1/nodes/n2")).contains("remove");
                assertThat(api.written("PATCH", "/api/v1/nodes/n3")).isNull();
            }
            Mockito.verify(helm).uninstall(anyString(), ArgumentMatchers.eq("platform-longhorn"),
                    ArgumentMatchers.eq("longhorn-system"), ArgumentMatchers.eq(Duration.ofMinutes(16)));
            Mockito.verifyNoMoreInteractions(helm);
            assertThat(output.getAll()).doesNotContain("private-cleanup");
        }
    }

    /** 开关回退再次失败时，第二次检查、Helm 返回失败和抛出异常的原因都要保留。 */
    @ParameterizedTest
    @CsvSource({"occupied,backup-late", "exit,退出码 17", "exception,发布条件已变化"})
    @ExtendWith(OutputCaptureExtension.class)
    void longhornRestoreFailureRetainsThePrimaryReason(String scenario, String reason, CapturedOutput output)
            throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        ComponentInstallRequestDTO request = longhornRequest("UNINSTALL", Map.of("confirmRelease", LonghornPlan.RELEASE));
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, false);
            confirmUninstall(controller(helm, api.client), request);
            // 打开开关已成功。恢复时分别模拟读取失败、携带新版本写回失败。
            api.afterWrite("PUT", LONGHORN_FLAG, () -> {
                api.get(LONGHORN_FLAG, deletionFlag(true));
                api.write("PUT", LONGHORN_FLAG, 403, forbiddenCleanup());
            });
            if ("occupied".equals(scenario)) {
                api.afterWrite("PUT", LONGHORN_FLAG, () -> {
                    api.forbid(LONGHORN_FLAG);
                    api.get("/apis/longhorn.io/v1beta2/backups", Map.of("items", List.of(
                            Map.of("metadata", Map.of("name", "backup-late")))));
                });
            } else if ("exit".equals(scenario)) {
                when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class)))
                        .thenReturn(new HelmResult(false, 17, "private-helm"));
            } else {
                when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class)))
                        .thenThrow(new CloudPlatformException(EnumResponseType.ERROR, "发布条件已变化"));
            }

            ComponentInstallResultDTO result = controller(helm, api.client).apply(request).getData();

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains(reason, "确认开关").doesNotContain("private-");
            ReleaseStatusDTO release = result.getReleases().getFirst();
            assertThat(release.getStatus()).isEqualTo("FAILED");
            assertThat(release.getMessage()).isEqualTo(result.getMessage());
            if ("occupied".equals(scenario)) {
                Mockito.verifyNoInteractions(helm);
                assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"true\"");
            } else {
                Mockito.verify(helm).uninstall(anyString(), ArgumentMatchers.eq("platform-longhorn"),
                        ArgumentMatchers.eq("longhorn-system"), ArgumentMatchers.eq(Duration.ofMinutes(16)));
                assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"false\"", "\"resourceVersion\":\"8\"");
            }
            assertThat(output.getAll()).doesNotContain("private-cleanup", "private-helm");
        }
    }

    /** 即使有平台标签和正确的确认名，缺少预检版本也不能写删除开关。 */
    @Test
    void unversionedUninstallNeverStartsHelm() throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        ComponentInstallRequestDTO request = longhornRequest("UNINSTALL", Map.of("confirmRelease", LonghornPlan.RELEASE));
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, false);
            ComponentInstallResultDTO result = controller(helm, api.client).apply(request).getData();

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains("预检");
            Mockito.verifyNoInteractions(helm);
            assertThat(api.written("PUT", LONGHORN_FLAG)).isNull();
        }
    }

    /** 复用真实预检构建执行请求，不能用测试常量绕过资源版本校验。 */
    static void confirmUninstall(ComponentInstallController endpoint, ComponentInstallRequestDTO request) {
        ComponentUninstallCheck check = endpoint.uninstallPreflight(request).getData();
        assertThat(check.blockReason()).isNull();
        assertThat(check.revision()).matches("[a-f0-9]{64}");
        request.getReleases().getFirst().setValues(Map.of(
                "confirmRelease", LonghornPlan.RELEASE, "uninstallRevision", check.revision()));
    }

    /** 预检不生成 Helm 凭据或写入开关，资源变更后原确认作废。 */
    @ParameterizedTest
    @ValueSource(strings = {"uid", "version", "added", "setting", "occupied", "external", "removed", "pending",
            "partial", "forbidden", "manager", "confirm"})
    void changesAfterReadOnlyUninstallPreviewStopExecution(String change) throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, false);
            ComponentInstallController endpoint = controller(helm, api.client);
            ComponentInstallRequestDTO req = longhornRequest("UNINSTALL", Map.of());
            confirmUninstall(endpoint, req);
            Mockito.verifyNoInteractions(helm);
            assertThat(api.written("PUT", LONGHORN_FLAG)).isNull();
            String path = "/api/v1/namespaces/longhorn-system/secrets";
            switch (change) {
                case "uid" -> api.get(path, Map.of("items", List.of(releaseSecret("changed", "42", "deployed"))));
                case "version" -> api.get(path, Map.of("items", List.of(releaseSecret("uid1", "43", "deployed"))));
                case "added" -> api.get(path, Map.of("items", List.of(releaseSecret("uid1", "42", "deployed"),
                        releaseSecret(2, "uid2", "43", "failed"))));
                case "setting" -> api.get(LONGHORN_FLAG, deletionFlag(true));
                case "occupied" -> api.get("/apis/longhorn.io/v1beta2/volumes",
                        Map.of("items", List.of(Map.of("metadata", Map.of("name", "new-volume")))));
                case "external" -> api.get(path, Map.of("items", List.of(releaseSecret("uid1", "42", "deployed"),
                        Map.of("metadata", Map.of("name", "foreign")))));
                case "removed" -> api.get(path, Map.of("items", List.of()));
                case "pending" -> api.get(path, Map.of("items", List.of(releaseSecret("uid1", "42", "pending-upgrade"))));
                case "partial" -> api.get("/api/v1/persistentvolumes",
                        Map.of("items", List.of(), "metadata", Map.of("continue", "another")));
                case "forbidden" -> api.forbid("/api/v1/persistentvolumeclaims");
                // 新出现的管理工作负载归属正确，仍须使原预检版本失效。
                case "manager" -> api.get("/apis/apps/v1/namespaces/longhorn-system/daemonsets/longhorn-manager",
                        Map.of("metadata", Map.of("name", "longhorn-manager", "uid", "new", "resourceVersion", "1",
                                "namespace", LonghornPlan.NS, "labels", Map.of("app.kubernetes.io/managed-by", "Helm"),
                                "annotations", Map.of("meta.helm.sh/release-name", LonghornPlan.RELEASE,
                                        "meta.helm.sh/release-namespace", LonghornPlan.NS))));
                case "confirm" -> {
                    // 保留原预检版本，只替换确认名，确保拒绝原因来自确认名不匹配。
                    ReleaseInstallSpecDTO spec = req.getReleases().getFirst();
                    spec.setValues(Map.of("confirmRelease", "other", "uninstallRevision",
                            spec.getValues().get("uninstallRevision")));
                }
                default -> throw new AssertionError(change);
            }

            ComponentInstallResultDTO result = endpoint.apply(req).getData();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus).containsExactly("SKIPPED");
            assertThat(result.getMessage()).isNotBlank().doesNotContain("private-");
            assertThat(api.written("PUT", LONGHORN_FLAG)).isNull();
            Mockito.verifyNoInteractions(helm);
        }
    }

    @Test
    void resourceOwnershipLostAfterOpeningFlagRestoresItAndSkipsHelm() throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, false);
            ComponentInstallController endpoint = controller(helm, api.client);
            ComponentInstallRequestDTO req = longhornRequest("UNINSTALL", Map.of());
            confirmUninstall(endpoint, req);
            api.afterWrite("PUT", LONGHORN_FLAG, () -> {
                openedFlag(api);
                api.get("/api/v1/namespaces/longhorn-system/secrets",
                        Map.of("items", List.of(releaseSecret("new-uid", "75", "deployed"))));
            });

            ComponentInstallResultDTO result = endpoint.apply(req).getData();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains("变化");
            assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"false\"");
            Mockito.verifyNoInteractions(helm);
        }
    }

    @Test
    void uninstallPreviewRejectsUnknownOwnershipAndTruncatedResultsWithoutWriting() throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, false);
            ComponentInstallController endpoint = controller(helm, api.client);
            ComponentInstallRequestDTO req = longhornRequest("UNINSTALL", Map.of());
            String secrets = "/api/v1/namespaces/longhorn-system/secrets";
            api.get(secrets, Map.of("items", List.of(releaseSecret("uid1", "42", "deployed")),
                    "metadata", Map.of("continue", "more")));
            ComponentUninstallCheck check = endpoint.uninstallPreflight(req).getData();
            assertThat(check.revision()).isNull();
            assertThat(check.blockReason()).isNotBlank();
            api.forbid(secrets);
            ComponentUninstallCheck denied = endpoint.uninstallPreflight(req).getData();
            assertThat(denied.revision()).isNull();
            assertThat(denied.blockReason()).doesNotContain("private-", "http", "403");
            assertThat(api.written("PUT", LONGHORN_FLAG)).isNull();
            Mockito.verifyNoInteractions(helm);
        }
    }

    /** 已调用 Helm 但没有明确的退出结果时，只允许核查，不能自动重放。 */
    @ParameterizedTest
    @ValueSource(strings = {"timeout", "empty", "exception"})
    void uninstallRechecksAdministratorAndReportsUnknownHelmOutcome(String mode) throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        if ("timeout".equals(mode)) {
            when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class)))
                    .thenReturn(new HelmResult(false, -1, "private-helm"));
        } else if ("exception".equals(mode)) {
            when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class)))
                    .thenThrow(new IllegalStateException("private-connection"));
        }
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, true);
            ComponentAuthorization auth = mock(ComponentAuthorization.class);
            ComponentInstallController endpoint = controller(helm, mock(ManifestApplier.class), api.client, auth);
            ComponentInstallRequestDTO req = longhornRequest("UNINSTALL", Map.of());
            confirmUninstall(endpoint, req);
            Mockito.verify(auth).checkCurrent(true);
            ComponentInstallResultDTO result = endpoint.apply(req).getData();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getReleases()).extracting(ReleaseStatusDTO::getStatus).containsExactly("UNKNOWN");
            assertThat(result.getMessage()).contains("核对").doesNotContain("private-");
            Mockito.verify(helm).uninstall(anyString(), anyString(), anyString(), any(Duration.class));
            Mockito.doThrow(new ComponentAuthorization.Denied("权限已撤销")).when(auth).checkCurrent(true);
            ComponentInstallResultDTO denied = endpoint.apply(req).getData();
            assertThat(denied.getReleases()).extracting(ReleaseStatusDTO::getStatus).containsExactly("SKIPPED");
            Mockito.verifyNoMoreInteractions(helm);
        }
    }

    static Map<String, Object> releaseSecret(String uid, String version, String state) {
        return releaseSecret(1, uid, version, state);
    }

    /** Helm 修订号与 Kubernetes 对象的 UID、资源版本相互独立。 */
    static Map<String, Object> releaseSecret(int revision, String uid, String version, String state) {
        Map<String, String> labels = Map.of("platform.coding/cluster", "c1", "owner", "helm",
                "name", LonghornPlan.RELEASE, "status", state, "version", String.valueOf(revision),
                "platform.coding/component", "longhorn", "platform.coding/managed", "true");
        return Map.of("type", "helm.sh/release.v1", "metadata", Map.of("labels", labels,
                "name", "sh.helm.release.v1.platform-longhorn.v" + revision,
                "uid", uid, "resourceVersion", version, "namespace", LonghornPlan.NS));
    }

    /** 模拟由本集群平台安装且没有存储占用的 Longhorn。 */
    static void prepareLonghornUninstall(KubernetesApiFixture api, boolean enabled) {
        Map<String, Object> secret = releaseSecret("uid1", "42", "deployed");
        api.get("/api/v1/namespaces/longhorn-system/secrets", Map.of("items", List.of(secret)));
        Map<String, Object> empty = Map.of("items", List.of());
        for (String path : List.of("/apis/storage.k8s.io/v1/storageclasses", "/api/v1/persistentvolumeclaims",
                "/api/v1/persistentvolumes", "/apis/storage.k8s.io/v1/volumeattachments", "/api/v1/nodes")) {
            api.get(path, empty);
        }
        String base = "/apis/longhorn.io/v1beta2/";
        for (String plural : List.of("volumes", "replicas", "volumeattachments", "snapshots", "backups",
                "backupvolumes", "backingimages", "backupbackingimages", "systembackups",
                "systemrestores", "orphans", "engines", "sharemanagers", "backingimagedatasources")) {
            api.get(base + plural, empty);
        }
        api.get(LONGHORN_FLAG, deletionFlag(enabled));
        api.write("PUT", LONGHORN_FLAG, 200, deletionFlag(true));
        // 写入后重读时返回服务端颁发的新版本，回退也需要独立的资源版本。
        api.afterWrite("PUT", LONGHORN_FLAG, () -> openedFlag(api));
    }

    /** 模拟写入成功后的版本 8 和正常回退后的版本 9，避免回退后读取到已失效的旧值。 */
    static void openedFlag(KubernetesApiFixture api) {
        api.get(LONGHORN_FLAG, deletionFlag(true));
        Map<String, Object> restored = flag("flag-uid", "9", "false");
        api.write("PUT", LONGHORN_FLAG, 200, restored);
        api.afterWrite("PUT", LONGHORN_FLAG, () -> api.get(LONGHORN_FLAG, restored));
    }

    static Map<String, Object> deletionFlag(boolean enabled) {
        return flag("flag-uid", enabled ? "8" : "7", String.valueOf(enabled));
    }

    static Map<String, Object> flag(String uid, String version, String value) {
        return Map.of("kind", "Setting", "apiVersion", "longhorn.io/v1beta2", "value", value,
                "metadata", Map.of("name", "deleting-confirmation-flag", "namespace", "longhorn-system",
                        "uid", uid, "resourceVersion", version));
    }

    private static Map<String, Object> forbiddenCleanup() {
        return Map.of("kind", "Status", "apiVersion", "v1", "code", 403,
                "reason", "Forbidden", "message", "private-cleanup");
    }

    /** GPU 发布标识合法后仍要重新探测集群，阻断时不能开始 Helm 或逐条执行。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void gpuRechecksLiveDraBeforeDispatch(boolean available) {
        HelmRunner helm = successfulHelm();
        ComponentAuthorization auth = mock(ComponentAuthorization.class);
        ComponentInstallController endpoint = controller(helm, mock(ManifestApplier.class),
                kubeClient("1", "36"), auth);
        ComponentInstallRequestDTO req = request(null, "platform-gpu-operator");
        req.setComponentCode("gpu-operator");
        ReleaseInstallSpecDTO spec = req.getReleases().getFirst();
        spec.setChartCode("gpu-operator");
        spec.setNamespace("gpu-operator");
        spec.setValues(Map.of("nfd", Map.of("enabled", true),
                "driver", Map.of("enabled", false, "nvidiaDriverCRD", Map.of("enabled", true)),
                "gpuCluster", Map.of("deployCR", true), "clusterPolicy", Map.of("deployCR", false)));
        GpuOperatorPreflightDTO live = new GpuOperatorPreflightDTO();
        live.setOperatorOwnership("ABSENT");
        live.setDraAvailable(available);
        live.setReleaseOwnership("ABSENT");
        live.setNfdOwnership("ABSENT");
        live.setPluginState("ABSENT");
        live.setDiscoveredGpuNodes(0);
        live.setReportedGpuNodes(0);
        live.setPrerequisitesAccess("ALLOWED");
        live.setNamespacePolicy("ABSENT");

        // 只替换实时探测，保留发布身份、策略校验和逐条授权。
        try (MockedConstruction<GpuOperatorPreflight> checks = Mockito.mockConstruction(GpuOperatorPreflight.class,
                (probe, context) -> when(probe.inspect("c1")).thenReturn(live))) {
            if (!available) {
                Assertions.assertThatThrownBy(() -> endpoint.apply(req)).hasMessageContaining("DRA");
                Mockito.verifyNoInteractions(helm, auth);
            } else {
                assertThat(endpoint.apply(req).getData().isSuccess()).isTrue();
                Mockito.verify(auth).checkCurrent(false);
                Mockito.verify(helm).apply(anyString(), any(), any(), ArgumentMatchers.eq("platform-gpu-operator"),
                        ArgumentMatchers.eq("gpu-operator"), anyMap());
            }
            assertThat(checks.constructed()).hasSize(1);
            Mockito.verify(checks.constructed().getFirst()).inspect("c1");
        }
    }

    /** Helm 失败只撤回本次新加且未留下发布记录的节点标记，不清理已有配置。 */
    @ParameterizedTest
    @CsvSource({"false,false,2", "false,true,1", "true,false,0"})
    void longhornRollsBackOnlyFreshUncommittedNodeLabels(boolean alreadyOwned, boolean releaseCreated, int writes)
            throws Exception {
        HelmRunner helm = successfulHelm();
        LonghornPlan plan = new LonghornPlan(List.of("n1"), "/mnt/longhorn", 1, 10);
        ComponentInstallRequestDTO req = longhornRequest("INSTALL", Map.of("platformLonghorn", plan));
        String secrets = "/api/v1/namespaces/longhorn-system/secrets";
        String nodePath = "/api/v1/nodes/n1";
        AtomicInteger edits = new AtomicInteger();
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            // 本地 API 返回预检成功，实际走节点校验和探测 Pod 的创建、日志读取及清理。
            successfulDiskProbe(api);
            api.get(secrets, Map.of("items", List.of()));
            api.get("/api/v1/nodes", Map.of("items", List.of(storageNode(alreadyOwned))));
            api.get(nodePath, storageNode(alreadyOwned));
            api.write("PATCH", nodePath, 200, storageNode(true));
            api.afterWrite("PATCH", nodePath, () -> {
                // 第一次写入后再次读取应能看到平台标记，第二次写入表示清理。
                api.get(nodePath, storageNode(edits.incrementAndGet() == 1));
            });
            when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
                if (releaseCreated) {
                    api.get(secrets, Map.of("items", List.of(Map.of("metadata", Map.of("name", "revision-1")))));
                }
                return new HelmResult(false, 1, "helm stopped");
            });

            ComponentInstallResultDTO result = controller(helm, api.client).apply(req).getData();

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains("安装失败").doesNotContain("helm stopped");
            String pods = "/api/v1/namespaces/kube-system/pods";
            assertThat(api.posted(pods)).contains("platform-longhorn-check-", "/mnt/longhorn", "n1");
            assertThat(api.written("DELETE", pods + "/disk-check")).isNotNull();
            assertThat(edits).hasValue(writes);
        }
    }

    /** 只模拟集群对检查 Pod 的响应，保留实际的节点校验和 Pod 管理流程。 */
    static void successfulDiskProbe(KubernetesApiFixture api) {
        String pods = "/api/v1/namespaces/kube-system/pods";
        String probe = pods + "/disk-check";
        Map<String, Object> pod = Map.of("apiVersion", "v1", "kind", "Pod",
                "metadata", Map.of("namespace", "kube-system", "name", "disk-check", "uid", "probe-uid"),
                "status", Map.of("phase", "Succeeded"));
        api.post(pods, pod);
        api.get(probe, pod);
        api.get(probe + "/log", "ok");
        api.write("DELETE", probe, 200, pod);
    }

    /** 两个标签和磁盘路径注解同时存在才是平台标记的节点。 */
    private static Map<String, Object> storageNode(boolean owned) {
        return storageNode("n1", owned);
    }

    static Map<String, Object> storageNode(String name, boolean owned) {
        Map<String, String> labels = owned
                ? Map.of(LonghornPlan.LABEL, "true", "node.longhorn.io/create-default-disk", "true") : Map.of();
        Map<String, String> annotations = owned ? Map.of(LonghornPlan.LABEL, "/mnt/longhorn") : Map.of();
        return Map.of("apiVersion", "v1", "kind", "Node", "metadata",
                Map.of("name", name, "uid", "uid-" + name, "labels", labels,
                        "annotations", annotations, "resourceVersion", "1"),
                "spec", Map.of("taints", List.of()), "status", Map.of(
                        "nodeInfo", Map.of("operatingSystem", "linux", "architecture", "amd64"),
                        "conditions", List.of(Map.of("type", "Ready", "status", "True"))));
    }

    /** 执行面不依赖 API 模块，使用约定的配方编码独立验证注册集合。 */
    private static Set<String> lifecycleCodes() {
        return Set.of("calico", "cert-manager", "csi-driver-nfs", "gpu-operator", "harbor", "istio", "longhorn",
                "metrics-server", "otel-operator", "prometheus-operator", "seaweedfs", "tekton");
    }

    /** 按名称从真实容器取值，防止专用生命周期装错组件或依赖普通安装的兼容分支。 */
    @ParameterizedTest(name = "{0} 应使用对应的执行面生命周期")
    @MethodSource("lifecycleCodes")
    void springSelectsTheExpectedLifecycleForEveryComponent(String code) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("helm", mock(HelmRunner.class));
            context.getBeanFactory().registerSingleton("manifests", mock(ManifestApplier.class));
            context.getBeanFactory().registerSingleton("charts", mock(ChartBundle.class));
            context.getBeanFactory().registerSingleton("clientFactory", mock(KubernetesClientFactory.class));
            context.getBeanFactory().registerSingleton("authorization", mock(ComponentAuthorization.class));
            // 不手动注册任何组件。必须通过安装包扫描找到包括 Longhorn 在内的全部实现。
            context.scan(ComponentLifecycle.class.getPackageName());
            context.refresh();
            ComponentLifecycle lifecycle = context.getBeansOfType(ComponentLifecycle.class).get(code);
            switch (code) {
                case "calico" -> assertThat(lifecycle).isInstanceOf(CalicoLifecycle.class);
                case "gpu-operator" -> assertThat(lifecycle).isInstanceOf(GpuOperatorLifecycle.class);
                case "harbor" -> assertThat(lifecycle).isInstanceOf(HarborLifecycle.class);
                case "istio" -> assertThat(lifecycle).isInstanceOf(IstioLifecycle.class);
                case "longhorn" -> assertThat(lifecycle).isInstanceOf(LonghornLifecycle.class);
                case "otel-operator" -> assertThat(lifecycle).isInstanceOf(OtelLifecycle.class);
                case "prometheus-operator" -> assertThat(lifecycle).isInstanceOf(PrometheusLifecycle.class);
                case "seaweedfs" -> assertThat(lifecycle).isInstanceOf(SeaweedLifecycle.class);
                case "tekton" -> assertThat(lifecycle).isInstanceOf(TektonLifecycle.class);
                case "metrics-server" -> assertThat(lifecycle.uninstallTargets()).hasSize(1);
                case "cert-manager" -> assertThat(lifecycle).isInstanceOf(CertManagerLifecycle.class);
                case "csi-driver-nfs" -> assertThat(lifecycle).isInstanceOf(CsiNfsLifecycle.class);
                default -> throw new AssertionError("未核对新组件的生命周期：" + code);
            }
        }
    }

    /** 卷快照内容归属 Longhorn 时必须在打开卸载确认开关前停止。 */
    @Test
    void longhornSnapshotContentsPreventUninstall() throws Exception {
        HelmRunner helm = mock(HelmRunner.class);
        ComponentInstallRequestDTO req = longhornRequest("UNINSTALL", Map.of("confirmRelease", LonghornPlan.RELEASE));
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            prepareLonghornUninstall(api, false);
            confirmUninstall(controller(helm, api.client), req);
            api.get("/apis/apiextensions.k8s.io/v1/customresourcedefinitions/"
                    + "volumesnapshotcontents.snapshot.storage.k8s.io", new CustomResourceDefinition());
            Map<String, Object> snapshot = Map.of("metadata", Map.of("name", "retained-snapshot"),
                    "spec", Map.of("driver", "driver.longhorn.io"));
            api.get("/apis/snapshot.storage.k8s.io/v1/volumesnapshotcontents", Map.of("items", List.of(snapshot)));

            ComponentInstallResultDTO result = controller(helm, api.client).apply(req).getData();

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains("Longhorn 卷快照内容", "retained-snapshot");
            Mockito.verifyNoInteractions(helm);
        }
    }

    static ComponentInstallRequestDTO longhornRequest(String action, Map<String, Object> values) {
        ComponentInstallRequestDTO request = request(null, LonghornPlan.RELEASE);
        request.setAction(action);
        request.setComponentCode("longhorn");
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        spec.setNamespace(LonghornPlan.NS);
        spec.setChartCode("longhorn");
        spec.setChartVersion(LonghornPlan.VERSION);
        spec.setValues(values);
        return request;
    }

    static HelmRunner successfulHelm() {
        HelmRunner helm = mock(HelmRunner.class);
        HelmResult ok = new HelmResult(true, 0, "");
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), ArgumentMatchers.anyBoolean()))
                .thenReturn(ok);
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenReturn(ok);
        return helm;
    }

    private static ComponentInstallRequestDTO request() {
        return request(null, "platform-metrics-server");
    }

    private static ComponentInstallRequestDTO request(String applyMode, String releaseName) {
        ReleaseInstallSpecDTO spec = new ReleaseInstallSpecDTO();
        spec.setReleaseName(releaseName);
        spec.setNamespace("kube-system");
        spec.setChartCode("metrics-server");
        spec.setChartVersion("1.0.0");
        spec.setValues(Map.of("args", List.of("--kubelet-insecure-tls")));
        spec.setApplyMode(applyMode);
        ComponentInstallRequestDTO req = new ComponentInstallRequestDTO();
        req.setClusterId("c1");
        req.setComponentCode("metrics-server");
        req.setAction("INSTALL");
        req.setReleases(List.of(spec));
        return req;
    }
}

package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.V1ApiextensionAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.ApiextensionsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.Resource;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.kube.ManifestApplier;
import com.coding.k8score.factory.KubernetesClientFactory;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ComponentInstallControllerTest {

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"istio,istio-gateway,external-gateway", "prometheus-operator,prometheus-operator,platform-kps"})
    void bothInstallOrdersCheckTheGatewayMonitor(String component, String chart, String release) {
        var helm = mock(HelmRunner.class);
        var ok = new HelmResult(true, 0, "ok");
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(ok);
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenReturn(ok);
        var kube = mock(io.fabric8.kubernetes.client.KubernetesClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        var ns = mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        var deployments = kube.apps().deployments();
        org.mockito.Mockito.doReturn(ns).when(deployments).inNamespace("istio-system");
        var deployment = mock(io.fabric8.kubernetes.client.dsl.RollableScalableResource.class);
        org.mockito.Mockito.doReturn(deployment).when(ns).withName("external-gateway");
        when(deployment.get()).thenReturn(null);
        var req = request(null, release);
        req.setComponentCode(component);
        req.getReleases().get(0).setChartCode(chart);
        req.getReleases().get(0).setNamespace("istio".equals(component) ? "istio-system" : "monitor");

        var result = controller(helm, kube).apply(req).getData();
        org.mockito.Mockito.verify(deployment).get();
        assertThat(result.isSuccess()).isEqualTo(!"istio".equals(component));
    }

    @Test
    void theEndpointIsPlatformBoundary() {
        assertThat(controller(mock(HelmRunner.class)).accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
    }

    @Test
    void itRendersThenAppliesAndReportsSuccess() {
        HelmRunner helm = mock(HelmRunner.class);
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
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
        try (var api = new KubernetesApiFixture()) {
            api.get("/api/v1/nodes", Map.of("apiVersion", "v1", "kind", "NodeList", "items", List.of(Map.of(
                    "metadata", Map.of("name", "gpu-node1", "uid", "wsl"),
                    "status", Map.of("conditions", List.of(Map.of("type", "Ready", "status", "Unknown",
                            "reason", "NodeStatusUnknown")))))));
            var helm = mock(HelmRunner.class);
            when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                    .thenReturn(new HelmResult(true, 0, "apiVersion: apps/v1\nkind: DaemonSet\nmetadata: {name: exporter}\n"));
            when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString()))
                    .thenReturn(new HelmResult(true, 0, ""));
            when(helm.applyComponent(anyString(), any(), any(), anyString(), anyString(), anyMap(), any(HelmRunner.ComponentWait.class)))
                    .thenReturn(new HelmResult(true, 0, "节点 gpu-node1 已离线"));
            var result = controller(helm, api.client).apply(request()).getData();
            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getMessage()).contains("gpu-node1");
            assertThat(result.getReleases().getFirst().getMessage()).contains("gpu-node1");
        }
    }

    @Test
    void revocationBetweenReleasesKeepsCompletedResultsAndSkipsAllPendingOnes() {
        var helm = mock(HelmRunner.class);
        var ok = new HelmResult(true, 0, "ok");
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(ok);
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenReturn(ok);
        var auth = mock(ComponentAuthorization.class);
        org.mockito.Mockito.doNothing().doThrow(new ComponentAuthorization.Denied("当前账号已无权管理集群组件"))
                .when(auth).checkCurrent(false);
        var req = request(null, "one");
        req.setReleases(List.of(req.getReleases().getFirst(), request(null, "two").getReleases().getFirst(),
                request(null, "three").getReleases().getFirst()));
        var result = controller(helm, mock(ManifestApplier.class), kubeClient("1", "35"), auth).apply(req).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("two 未执行", "已无权");
        assertThat(result.getReleases()).extracting(r -> r.getReleaseName()).containsExactly("one", "two", "three");
        assertThat(result.getReleases()).extracting(r -> r.getStatus()).containsExactly("SUCCESS", "SKIPPED", "SKIPPED");
        org.mockito.Mockito.verify(helm).renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean());
        org.mockito.Mockito.verify(helm).apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
    }

    @Test
    void aFailedAuthorizationLookupCannotRunHelmOrExposeInternalErrors() {
        var helm = mock(HelmRunner.class);
        var auth = mock(ComponentAuthorization.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("query diagnostic")).when(auth).checkCurrent(false);
        var r = controller(helm, mock(ManifestApplier.class), kubeClient("1", "35"), auth).apply(request()).getData();
        assertThat(r.getReleases().getFirst().getStatus()).isEqualTo("SKIPPED");
        assertThat(r.getMessage()).contains("无法核实").doesNotContain("query diagnostic", "已无权");
        org.mockito.Mockito.verifyNoInteractions(helm);
    }

    @Test
    void aRenderFailureStopsBeforeTouchingTheCluster() {
        HelmRunner helm = mock(HelmRunner.class);
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(new HelmResult(false, 1, "values path not found"));

        ComponentInstallResultDTO r = controller(helm).apply(request()).getData();

        assertThat(r.isSuccess()).isFalse();
        assertThat(r.getMessage()).contains("预检");
        org.mockito.Mockito.verify(helm, org.mockito.Mockito.never())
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
        var request = request(null, "platform-tigera-operator");
        request.setAction(action);
        request.setComponentCode("calico");
        var spec = request.getReleases().getFirst();
        spec.setNamespace("tigera-operator");
        spec.setChartCode("tigera-operator");
        spec.setChartVersion("v3.33.0");
        spec.setValues(Map.of("installation", Map.of("enabled", true)));
        return request;
    }

    private static HelmRunner calicoHelm(Runnable onApply, boolean success) {
        var helm = mock(HelmRunner.class);
        var ok = new HelmResult(true, 0, "ok");
        when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(ok);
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
        try (var api = new KubernetesApiFixture()) {
            var helm = calicoHelm(() -> api.get(CALICO_CONFIG, calicoConfig("Disabled")), true);
            var request = calicoRequest("INSTALL");
            request.getReleases().getFirst().setCalicoHostEndpointAutoCreate(false);
            var result = controller(helm, api.client).apply(request).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
            assertThat(api.written("PATCH", CALICO_CONFIG)).isNull();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void calicoEditReadsLiveModeAndPatchesOnlyTheExplicitSwitch(boolean enable) throws Exception {
        try (var api = new KubernetesApiFixture()) {
            platformCalico(api);
            var controller = controller(calicoHelm(() -> {}, true), api.client);
            String desired = enable ? "Enabled" : "Disabled";
            api.get(CALICO_CONFIG, calicoConfig(enable ? "Disabled" : "Enabled"));
            var live = controller.calicoHostEndpoint("c1").getData();
            assertThat(live.enabled()).isEqualTo(!enable);
            assertThat(live.editable()).isTrue();
            assertThat(live.resourceVersion()).isEqualTo("37");
            api.write("PATCH", CALICO_CONFIG, 200, calicoConfig(desired));
            var request = calicoRequest("UPGRADE");
            var spec = request.getReleases().getFirst();
            spec.setCalicoHostEndpointAutoCreate(enable);
            spec.setCalicoHostEndpointResourceVersion(live.resourceVersion());
            var result = controller.apply(request).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
            var patch = tools.jackson.databind.json.JsonMapper.builder().build()
                    .readValue(api.written("PATCH", CALICO_CONFIG), Map.class);
            assertThat(patch).isEqualTo(Map.of("metadata", Map.of("resourceVersion", "37"),
                    "spec", Map.of("controllers", Map.of("node", Map.of("hostEndpoint", Map.of("autoCreate", desired))))));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"stale", "missing-version", "external", "legacy",
            "missing-config", "custom-template", "no-default"})
    void calicoRejectsUnsafeEditsBeforeApplyingTheOperator(String scenario) throws Exception {
        try (var api = new KubernetesApiFixture()) {
            if (!"external".equals(scenario)) {
                platformCalico(api);
            }
            var helm = calicoHelm(() -> {}, true);
            var controller = controller(helm, api.client);
            boolean legacy = "legacy".equals(scenario);
            var config = calicoConfig("Enabled");
            if ("custom-template".equals(scenario) || "no-default".equals(scenario)) {
                var mode = "custom-template".equals(scenario)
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
            var live = controller.calicoHostEndpoint("c1").getData();
            if ("missing-config".equals(scenario)) {
                assertThat(live.enabled()).isNull();
            }
            else {
                assertThat(live.enabled()).isTrue();
            }
            assertThat(live.editable()).isEqualTo("stale".equals(scenario) || "missing-version".equals(scenario));
            var request = calicoRequest("UPGRADE");
            var spec = request.getReleases().getFirst();
            spec.setCalicoHostEndpointAutoCreate(false);
            if (!"missing-version".equals(scenario)) {
                spec.setCalicoHostEndpointResourceVersion("stale".equals(scenario) ? "36" : "37");
            }
            var result = controller.apply(request).getData();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains(live.editable() ? "刷新" : live.reason());
            assertThat(api.written("PATCH", CALICO_CONFIG)).isNull();
            org.mockito.Mockito.verify(helm, org.mockito.Mockito.never())
                    .apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
        }
    }

    @Test
    void aMissingHostEndpointSectionDefaultsToOffOnAnExistingNodeController() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            platformCalico(api);
            var config = new java.util.HashMap<>(calicoConfig("Enabled"));
            config.put("spec", Map.of("controllers", Map.of("node", Map.of("syncLabels", "Enabled"))));
            api.get(CALICO_CONFIG, config);
            var live = controller(mock(HelmRunner.class), api.client).calicoHostEndpoint("c1").getData();
            assertThat(live.enabled()).isFalse();
            assertThat(live.editable()).isTrue();
        }
    }

    @Test
    void aFreshCalicoInstallPatchesOnlyHostEndpointDefaultsAfterHelm() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            var helm = calicoHelm(() -> api.get(CALICO_CONFIG, calicoConfig("Disabled")), true);
            api.write("PATCH", CALICO_CONFIG, 200, calicoConfig("Enabled"));
            var result = controller(helm, api.client).apply(calicoRequest("INSTALL")).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
            var patch = tools.jackson.databind.json.JsonMapper.builder().build()
                    .readValue(api.written("PATCH", CALICO_CONFIG), Map.class);
            assertThat(patch).isEqualTo(Map.of("metadata", Map.of("resourceVersion", "37"),
                    "spec", Map.of("controllers", Map.of("node", Map.of("hostEndpoint", Map.of(
                            "autoCreate", "Enabled", "createDefaultHostEndpoint", "Enabled"))))));
            assertThat(api.posted("/apis/projectcalico.org/v3/kubecontrollersconfigurations")).isNull();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "upgrade", "existing-config", "existing-installation", "already-enabled", "helm-failure"})
    void calicoDoesNotOverrideExistingSettingsOrWriteAfterHelmFailure(String scenario) throws Exception {
        try (var api = new KubernetesApiFixture()) {
            if ("existing-config".equals(scenario)) {
                api.get(CALICO_CONFIG, calicoConfig("Disabled"));
            }
            if ("existing-installation".equals(scenario)) {
                api.get(CALICO_INSTALLATION, Map.of(
                        "kind", "Installation", "apiVersion", "operator.tigera.io/v1", "metadata", Map.of("name", "default")));
            }
            boolean success = !"helm-failure".equals(scenario);
            var helm = calicoHelm(() -> api.get(CALICO_CONFIG,
                    calicoConfig("already-enabled".equals(scenario) ? "Enabled" : "Disabled")), success);
            var request = calicoRequest("upgrade".equals(scenario) ? "UPGRADE" : "INSTALL");
            var result = controller(helm, api.client).apply(request).getData();
            assertThat(result.isSuccess()).as(result.getMessage()).isEqualTo(success);
            assertThat(api.written("PATCH", CALICO_CONFIG)).isNull();
        }
    }

    @Test
    void calicoReportsAConflictWithoutOverwritingConcurrentChanges() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            var helm = calicoHelm(() -> api.get(CALICO_CONFIG, calicoConfig("Disabled")), true);
            api.write("PATCH", CALICO_CONFIG, 409, Map.of("kind", "Status", "apiVersion", "v1",
                    "code", 409, "reason", "Conflict", "message", "configuration changed"));
            var result = controller(helm, api.client).apply(calicoRequest("INSTALL")).getData();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getMessage()).contains("Calico 已安装", "HostEndpoint", "configuration changed");
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void calicoTimesOutWithoutSeedingAnIncompleteControllersConfiguration() {
        var kube = mock(KubernetesClient.class);
        var resources = mock(io.fabric8.kubernetes.client.dsl.MixedOperation.class);
        var config = mock(Resource.class);
        when(kube.genericKubernetesResources(any(io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext.class)))
                .thenReturn(resources);
        when(resources.withName("default")).thenReturn(config);
        when(config.waitUntilCondition(any(), org.mockito.ArgumentMatchers.eq(3L),
                org.mockito.ArgumentMatchers.eq(java.util.concurrent.TimeUnit.MINUTES)))
                .thenThrow(mock(io.fabric8.kubernetes.client.KubernetesClientTimeoutException.class));
        var result = controller(calicoHelm(() -> {}, true), kube).apply(calicoRequest("INSTALL")).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("Calico 已安装", "HostEndpoint 初始化超时", "calico-kube-controllers");
        org.mockito.Mockito.verify(config, org.mockito.Mockito.never()).create();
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
        org.mockito.Mockito.verify(helm, org.mockito.Mockito.never())
                .apply(anyString(), any(), any(), anyString(), anyString(), anyMap());
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<java.util.List<String>> crds =
                org.mockito.ArgumentCaptor.forClass(java.util.List.class);
        org.mockito.Mockito.verify(manifests).waitCrdsEstablished(anyString(), crds.capture());
        assertThat(crds.getValue()).containsExactly("installations.operator.tigera.io");
        // 清单里缺 namespace 的命名空间级对象落到 release 的命名空间，而不是静默进 default
        org.mockito.Mockito.verify(manifests).applyServerSide(anyString(), anyString(),
                org.mockito.ArgumentMatchers.eq(request("SERVER_SIDE_APPLY", "platform-calico-crds")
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

        org.mockito.Mockito.verify(helm).renderFull(
                anyString(), any(), any(), anyString(),
                org.mockito.ArgumentMatchers.eq("1.37"),
                org.mockito.ArgumentMatchers.eq(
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
        org.mockito.Mockito.verify(helm, org.mockito.Mockito.never())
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
        String encoded = java.util.Base64.getEncoder().encodeToString(
                "s3cret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var secret = new io.fabric8.kubernetes.api.model.SecretBuilder()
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
    private static io.fabric8.kubernetes.client.KubernetesClient kubeWithHarborSecret(
            io.fabric8.kubernetes.api.model.Secret secret) {
        io.fabric8.kubernetes.client.KubernetesClient client = kubeClient("1", "35");
        io.fabric8.kubernetes.client.dsl.MixedOperation secrets =
                mock(io.fabric8.kubernetes.client.dsl.MixedOperation.class);
        io.fabric8.kubernetes.client.dsl.NonNamespaceOperation namespaceOp =
                mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        io.fabric8.kubernetes.client.dsl.Resource named =
                mock(io.fabric8.kubernetes.client.dsl.Resource.class);
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("harbor")).thenReturn(namespaceOp);
        when(namespaceOp.withName("platform-harbor-secrets")).thenReturn(named);
        when(named.get()).thenReturn(secret);
        return client;
    }

    private static com.coding.common.models.k8s.dto.HarborSecretsRequestDTO harborSecrets() {
        com.coding.common.models.k8s.dto.HarborSecretsRequestDTO req =
                new com.coding.common.models.k8s.dto.HarborSecretsRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("harbor");
        req.setSecretName("platform-harbor-secrets");
        return req;
    }

    /** 模拟集群发现：k8s 1.3x 只提供 MutatingAdmissionPolicy 的 v1 */
    private static io.fabric8.kubernetes.client.KubernetesClient kubeClient(String major, String minor) {
        io.fabric8.kubernetes.client.KubernetesClient client =
                mock(io.fabric8.kubernetes.client.KubernetesClient.class);
        io.fabric8.kubernetes.client.VersionInfo version =
                mock(io.fabric8.kubernetes.client.VersionInfo.class);
        when(version.getMajor()).thenReturn(major);
        when(version.getMinor()).thenReturn(minor);
        when(client.getKubernetesVersion()).thenReturn(version);
        when(client.getApiResources("admissionregistration.k8s.io/v1")).thenReturn(
                new io.fabric8.kubernetes.api.model.APIResourceListBuilder()
                        .withResources(List.of(new io.fabric8.kubernetes.api.model.APIResourceBuilder()
                                .withName("mutatingadmissionpolicies").build()))
                        .build());
        when(client.getApiResources("admissionregistration.k8s.io/v1beta1")).thenReturn(
                new io.fabric8.kubernetes.api.model.APIResourceListBuilder().build());
        when(client.getApiResources("admissionregistration.k8s.io/v1alpha1")).thenReturn(
                new io.fabric8.kubernetes.api.model.APIResourceListBuilder().build());
        return client;
    }

    private static ComponentInstallController controller(HelmRunner helm) {
        return controller(helm, kubeClient("1", "35"));
    }

    private static ComponentInstallController controller(
            HelmRunner helm, io.fabric8.kubernetes.client.KubernetesClient kube) {
        return controller(helm, mock(ManifestApplier.class), kube);
    }

    private static ComponentInstallController controller(
            HelmRunner helm, ManifestApplier manifests, io.fabric8.kubernetes.client.KubernetesClient kube) {
        return controller(helm, manifests, kube, mock(ComponentAuthorization.class));
    }

    private static ComponentInstallController controller(HelmRunner helm, ManifestApplier manifests,
            KubernetesClient kube, ComponentAuthorization auth) {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        when(factory.adminKubeconfig("c1")).thenReturn("apiVersion: v1\nkind: Config\n");
        when(factory.getAdminClient("c1")).thenReturn(kube);
        ChartBundle bundle = mock(ChartBundle.class);
        when(bundle.chartDir(anyString(), anyString())).thenReturn(Path.of("/tmp/chart"));
        when(bundle.chartDir("tigera-operator", "v3.33.0"))
                .thenReturn(Path.of("src/main/resources/charts/components/tigera-operator/v3.33.0/chart"));
        return new ComponentInstallController(helm, manifests, bundle, factory,
                mock(ResourceAccessResolver.class), mock(com.coding.k8sserver.components.ChartImageCatalogService.class), auth);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void istioAndHarborPreserveEachOthersListenersAndCertificateSettings() {
        var kube = mock(KubernetesClient.class);
        var ext = mock(ApiextensionsAPIGroupDSL.class);
        var v1 = mock(V1ApiextensionAPIGroupDSL.class);
        var crds = mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        var crd = mock(Resource.class);
        when(kube.apiextensions()).thenReturn(ext);
        when(ext.v1()).thenReturn(v1);
        when(v1.customResourceDefinitions()).thenReturn(crds);
        when(crds.withName(ExternalGatewayObjects.CRD_NAME)).thenReturn(crd);
        when(crd.get()).thenReturn(new CustomResourceDefinition());
        var ns = mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        var gateways = mock(io.fabric8.kubernetes.client.dsl.MixedOperation.class);
        when(kube.genericKubernetesResources(ExternalGatewayObjects.CRD)).thenReturn(gateways);
        when(gateways.inNamespace("istio-system")).thenReturn(ns);
        var resource = mock(io.fabric8.kubernetes.client.dsl.Resource.class, org.mockito.Mockito.RETURNS_SELF);
        when(ns.withName("external-gateway")).thenReturn(resource);
        when(ns.resource(any(GenericKubernetesResource.class))).thenReturn(resource);
        var controller = controller(mock(HelmRunner.class), kube);
        var http = new GatewayListenerDTO();
        http.setName("http");
        http.setProtocol("HTTP");
        http.setPort(80);
        var labels = Map.of("ingress.platform.coding/ports", "true");
        var gateway = ExternalGatewayObjects.buildWithSpecs("istio-system", "external-gateway", "external-gateway",
                ExternalGatewayObjects.listenerSpecs(List.of(http)), labels);
        var settings = new AppGatewayHttps.Settings("old.example.org", "old-tls");
        ExternalGatewayObjects.setApplicationHttps(gateway, settings);
        when(resource.get()).thenReturn(gateway);

        var request = new ExternalGatewayRequestDTO();
        request.setClusterId("c1");
        request.setNamespace("istio-system");
        request.setName("external-gateway");
        request.setServiceName("external-gateway");
        var harbor = new GatewayListenerDTO();
        harbor.setName("harbor-https");
        harbor.setHostname("harbor.example.org");
        harbor.setTlsSecret("harbor-tls");
        harbor.setProtocol("HTTPS");
        harbor.setPort(443);
        request.setListeners(List.of(harbor));
        request.setMerge(true);
        assertThat(controller.externalGateway(request).getData()).isTrue();
        var captor = org.mockito.ArgumentCaptor.forClass(GenericKubernetesResource.class);
        org.mockito.Mockito.verify(ns).resource(captor.capture());
        var merged = captor.getValue();
        assertThat(ExternalGatewayObjects.configuredHttps(merged)).isEqualTo(settings);
        assertThat(ExternalGatewayObjects.allowedListenerLabelsOf(merged)).isEqualTo(labels);
        assertThat(merged.getAdditionalProperties().get("spec").toString()).contains("http", "harbor-https");

        when(resource.get()).thenReturn(merged);
        request.setIstioHttps(new AppGatewayHttps.Settings("new.example.org", "new-tls"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> controller.externalGateway(request))
                .hasMessageContaining("只有 Istio 组件");
        request.setMerge(false);
        request.setAllowedListenerLabels(labels);
        http.setName("replacement");
        request.setListeners(List.of(http));
        assertThat(controller.externalGateway(request).getData()).isTrue();
        org.mockito.Mockito.verify(ns, org.mockito.Mockito.times(2)).resource(captor.capture());
        var reapplied = captor.getValue();
        assertThat(ExternalGatewayObjects.configuredHttps(reapplied)).isEqualTo(request.getIstioHttps());
        var spec = (Map<?, ?>) reapplied.getAdditionalProperties().get("spec");
        assertThat(spec.get("listeners")).isEqualTo(ExternalGatewayObjects.listenerSpecs(List.of(harbor, http)));
    }

    @Test
    void tektonOnlyBootstrapsCrdsOnceAndKeepsTheConfigDuringUpdates() {
        for (String action : List.of("INSTALL", "EDIT", "UPGRADE")) {
            var req = request(null, "platform-tekton-operator");
            req.setComponentCode("tekton");
            req.setAction(action);
            var bootstrap = req.getReleases().getFirst();
            var complete = request(null, "platform-tekton-operator").getReleases().getFirst();
            for (var spec : List.of(bootstrap, complete)) {
                spec.setChartCode("tekton-operator");
                spec.setNamespace("tekton-operator");
            }
            complete.setValues(Map.of("extraObjects", List.of(Map.of("kind", "TektonConfig"))));
            req.setReleases(List.of(bootstrap, complete));
            var helm = mock(HelmRunner.class);
            var ok = new HelmResult(true, 0, "");
            boolean installed = !"INSTALL".equals(action);
            when(helm.hasSuccessfulRevision(anyString(), anyString(), anyString())).thenReturn(installed);
            when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(ok);
            when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
            var withConfig = new java.util.ArrayList<Boolean>();
            when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
                withConfig.add(java.nio.file.Files.readString(call.getArgument(2)).contains("TektonConfig"));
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
            var helm = mock(HelmRunner.class);
            var ok = new HelmResult(true, 0, "");
            var req = request(null, "platform-otel-operator");
            req.setComponentCode("otel-operator");
            req.setAction(action);
            var bootstrap = req.getReleases().getFirst();
            var complete = request(null, "platform-otel-operator").getReleases().getFirst();
            for (var spec : List.of(bootstrap, complete)) {
                spec.setChartCode("otel-operator");
                spec.setNamespace("opentelemetry-operator-system");
            }
            complete.setValues(Map.of("extraObjects", List.of(Map.of("kind", "OpenTelemetryCollector"))));
            var tempo = request(null, "platform-tempo").getReleases().getFirst();
            tempo.setChartCode("tempo");
            req.setReleases(List.of(bootstrap, tempo, complete));
            when(helm.hasSuccessfulRevision(anyString(), anyString(), anyString())).thenReturn(installed);
            when(helm.renderComponent(anyString(), any(), any(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(ok);
            when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenReturn(ok);
            var applied = new java.util.ArrayList<String>();
            when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
                String name = call.getArgument(3);
                applied.add(name);
                return failTempo && name.equals("platform-tempo") ? new HelmResult(false, 1, "failed") : ok;
            });
            var result = controller(helm).apply(req).getData();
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

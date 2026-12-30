package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppInjectDTO;
import com.coding.common.models.app.AppNodeDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.services.IngressPortService.PortRange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证应用发布对流水线路由及集群信息的传递。 */
class AppReleasePipelineTest {

    private static final PortRange POOL = new PortRange(20000, 20999);

    private final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    private final PlatformAppReleaseMapper releases = mock(PlatformAppReleaseMapper.class);
    private final AppDependencyService dependencies = mock(AppDependencyService.class);
    private final PlatformAppServiceMapper services = mock(PlatformAppServiceMapper.class);
    private final IngressPortService ports = mock(IngressPortService.class);
    private final IngressListenerSync sync = mock(IngressListenerSync.class);
    private final AppReleasePipeline pipeline =
            new AppReleasePipeline(apps, releases, dependencies, services, ports, sync, mock(AppControlPlaneGuard.class),
                    new AppVolumeGuard(mock(RestrictedResourceAccess.class)), Mockito.mock(NodePortAllocator.class));
    private PlatformApplication app;

    @BeforeEach
    void setUp() {
        app = new PlatformApplication();
        app.setId("app1");
        app.setTenantId("t1");
        app.setClusterId("c1");
        app.setNamespace("demo");
        app.setSlug("shop");
        when(apps.selectById("app1")).thenReturn(app);
        when(dependencies.notReady(any())).thenReturn(List.of());
        when(dependencies.connectionsOf(any(), anyString(), anyString(), anyString())).thenReturn(Map.of());
        when(ports.currentPool("c1")).thenReturn(POOL);
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(2).run();
            invocation.<Runnable>getArgument(3).run();
            return null;
        }).when(sync).syncAllocating(anyString(), anyString(), any(), any());
    }

    private static Map<String, Object> svc(String expose) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("imageRepo", "nginx");
        d.put("imageTag", "1");
        d.put("port", 8080);
        if (expose != null) {
            d.put("expose", expose);
        }
        return d;
    }

    private PlatformAppExecution execution(Map<String, Map<String, Object>> services) {
        PlatformAppRelease release = new PlatformAppRelease();
        release.setAppId("app1");
        release.setReleaseNo(3);
        release.setSnapshotJson(new AppSnapshot(services, List.of()).toJson());
        when(releases.selectByNo("app1", 3)).thenReturn(release);
        PlatformAppExecution e = new PlatformAppExecution();
        e.setAppId("app1");
        e.setReleaseNo(3);
        return e;
    }

    private static PlatformAppService row(String key, Map<String, Object> desired) {
        PlatformAppService r = new PlatformAppService();
        r.setAppId("app1");
        r.setServiceKey(key);
        r.setDesiredJson(JsonMapper.builder().build().writeValueAsString(desired));
        r.setPendingDelete(false);
        return r;
    }

    @Test
    @SuppressWarnings("unchecked")
    void renderAddsRouteAndClusterIp() {
        when(ports.portOf("app1", "api")).thenReturn(20003);

        AppRenderRequestDTO req = pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", svc("gateway-tcp")), List.of()));

        AppNodeDTO node = req.getSpec().getNodes().get(0);
        assertThat(node.getParams()).containsEntry("expose", "none");
        assertThat((Map<String, Object>) node.getParams().get("route")).isEqualTo(Map.of(
                "kind", "tcp", "parentName", "platform-ingress", "sectionName", "p20003"));
    }

    /** 历史快照没有经过新建表单，预检和构建渲染请求都要核对变量和配置文件引用。 */
    @Test
    void invalidStableAndCanarySnapshotsStopValidationAndRendering() {
        ConnInfo db = ConnInfo.of("mysql", "db", 3306).extra(Map.of("username", "root")).build();
        when(dependencies.connectionsOf(any(), eq("t1"), eq("app1"), eq("demo"))).thenReturn(Map.of("db", db));
        Map<String, Object> stable = svc(null);
        stable.put("env", List.of(Map.of("name", "PASS", "kind", "SECRET", "secretKey", "p"),
                Map.of("name", "BROKEN", "kind", "REF", "value", "${api}")));
        Map<String, Object> canary = svc(null);
        canary.put("env", List.of(Map.of("name", "KEY", "kind", "SECRET", "secretName", "demo")));
        canary.put("configFiles", List.of(Map.of("path", "/app.yaml", "content", "user: ${db.username}")));
        Map<String, Object> combined = AppCanary.with(stable, new AppCanary.Spec(canary, 1, 10, null));
        AppSnapshot snapshot = AppSnapshot.parse(new AppSnapshot(Map.of("api", combined), List.of()).toJson());

        List<String> issues = pipeline.validate(app, snapshot);

        assertThat(issues).hasSize(4).allMatch(message -> message.startsWith("api："));
        assertThat(String.join(" ", issues)).contains("PASS", "BROKEN", "KEY", "/app.yaml", "${db.username}")
                .doesNotContain("root");
        assertThat(pipeline.problems(app, snapshot)).isEqualTo(issues);
        assertThatThrownBy(() -> pipeline.buildRequest(app, 3, snapshot))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining(String.join("；", issues));
    }

    /** 环境变量列表或行结构损坏时，不能把原服务当作没有环境变量继续发布。 */
    @Test
    void malformedSnapshotEnvironmentCannotDisappearBeforePreflight() {
        for (Object malformed : List.of("not-a-list", List.of("not-a-row"),
                List.of(Map.of("name", "HOST", "value", "ok"), false))) {
            Map<String, Object> desired = svc(null);
            desired.put("env", malformed);
            AppSnapshot snapshot = new AppSnapshot(Map.of("api", desired), List.of());
            assertThat(pipeline.validate(app, snapshot)).singleElement()
                    .satisfies(message -> assertThat(message).contains("api", "环境变量"));
            assertThatThrownBy(() -> pipeline.buildRequest(app, 3, snapshot)).hasMessageContaining("环境变量");
        }
    }

    /** 稳定版和灰度版独立编号，同一节点的凭据在应用命名空间中只引用一次副本名。 */
    @Test
    void stableAndCanaryReuseSecretsOnlyWithinTheirOwnNode() {
        ConnInfo db = ConnInfo.of("mysql", "db", 3306).secret("mwdep-app-db-copy", "u", "p").build();
        when(dependencies.connectionsOf(any(), eq("t1"), eq("app1"), eq("demo"))).thenReturn(Map.of("db", db));
        Map<String, Object> stable = svc(null);
        stable.put("env", List.of(Map.of("name", "URL", "value", "p=${db.password}"),
                Map.of("name", "ALSO", "value", "p=${db.password}")));
        Map<String, Object> canary = svc(null);
        canary.put("env", List.of(Map.of("name", "USER", "value", "u=${db.username}")));
        Map<String, Object> combined = AppCanary.with(stable, new AppCanary.Spec(canary, 1, 10, null));
        AppSnapshot snapshot = new AppSnapshot(Map.of("api", combined), List.of());
        String before = snapshot.toJson();

        assertThat(pipeline.validate(app, snapshot)).isEmpty();
        AppRenderRequestDTO request = pipeline.buildRequest(app, 3, snapshot);

        List<AppInjectDTO> primary = request.getInjectByNode().get("api");
        List<AppInjectDTO> preview = request.getInjectByNode().get("api-canary");
        assertThat(primary).extracting(AppInjectDTO::getName).containsExactly("_REF_0", "URL", "ALSO");
        assertThat(primary.getFirst()).isEqualTo(AppInjectDTO.secret("_REF_0", "mwdep-app-db-copy", "p"));
        assertThat(primary.getLast().getValue()).isEqualTo("p=$(_REF_0)");
        assertThat(preview).extracting(AppInjectDTO::getName).containsExactly("_REF_0", "USER");
        assertThat(preview.getFirst()).isEqualTo(AppInjectDTO.secret("_REF_0", "mwdep-app-db-copy", "u"));
        assertThat(preview.getLast().getValue()).isEqualTo("u=$(_REF_0)");
        assertThat(snapshot.toJson()).isEqualTo(before);
    }

    @Test
    void renderFailsWithoutAllocatedPort() {
        when(ports.portOf("app1", "api")).thenReturn(null);

        assertThatThrownBy(() -> pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", svc("gateway-http")), List.of()))).hasMessageContaining("端口");
    }

    @Test
    @SuppressWarnings("unchecked")
    void previewRendersWithoutAllocatedPort() {
        // 下线后重新上线：端口在 PRECHECK 才重新分配，预览不能因此报「渲染失败」挡住发布
        when(ports.portOf("app1", "api")).thenReturn(null);

        AppRenderRequestDTO req = pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", svc("gateway-http")), List.of()), true);

        Map<String, Object> route = (Map<String, Object>) req.getSpec().getNodes().get(0).getParams().get("route");
        assertThat(route).containsEntry("kind", "http");
    }

    @Test
    @SuppressWarnings("unchecked")
    void httpsUsesThePlatformHostAndRendersOnlyThePlainHttpRoute() {
        Map<String, Object> spec = svc("gateway-https");
        spec.put("gatewayPathPrefix", "/hooks");
        spec.put("probeType", "tcp");
        LinkedHashMap<String, Object> draft = new LinkedHashMap<>(spec);
        draft.put("gatewayPathPrefix", "/new");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", draft)));
        when(ports.portOf("app1", "api")).thenReturn(20003);
        pipeline.check(execution(Map.of("api", spec)));
        verify(ports).lock("c1", "demo", "app1", "api", "HTTPS", POOL);
        verify(ports).allocate("c1", "demo", "app1", "api", "HTTPS", POOL);
        AppRenderRequestDTO req = pipeline.buildRequest(app, 3, new AppSnapshot(Map.of("api", spec), List.of()));
        Map<String, Object> params = req.getSpec().getNodes().get(0).getParams();
        assertThat(params).containsEntry("expose", "none")
                .doesNotContainKeys("nodePort", "gatewayTlsSecret", "gatewayHostname", "gatewayPathPrefix", "protocol");
        assertThat(params.toString()).doesNotContain("ackcp-cloud-tls");
        assertThat((Map<String, Object>) params.get("route"))
                .containsEntry("kind", "http").containsEntry("sectionName", "p20003-https")
                .doesNotContainKey("hostname").containsEntry("pathPrefix", "/hooks");
    }

    @Test
    void precheckReallocatesAfterOfflineAndSyncs() {
        PlatformAppExecution e = execution(Map.of("api", svc("gateway-tcp")));
        when(ports.portOf("app1", "api")).thenReturn(null);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("gateway-tcp"))));

        pipeline.check(e);

        verify(ports).allocate("c1", "demo", "app1", "api", "TCP", POOL);
        verify(sync).syncAllocating(eq("c1"), eq("demo"), any(), any());
    }

    @Test
    void precheckFailsWhenListenerSetUnsupported() {
        PlatformAppExecution e = execution(Map.of("api", svc("gateway-http")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("gateway-http"))));
        doThrow(new CloudPlatformException(EnumResponseType.ERROR, "集群缺少 ListenerSet CRD 或入口 Gateway"))
                .when(sync).syncAllocating(eq("c1"), eq("demo"), any(), any());

        assertThatThrownBy(() -> pipeline.check(e)).hasMessageContaining("ListenerSet");
    }

    @Test
    void precheckFailsWithoutPool() {
        PlatformAppExecution e = execution(Map.of("api", svc("gateway-http")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("gateway-http"))));
        when(ports.currentPool("c1")).thenReturn(null);

        assertThatThrownBy(() -> pipeline.check(e)).hasMessageContaining("端口池");
        verify(sync, never()).syncAllocating(anyString(), anyString(), any(), any());
    }

    @Test
    void precheckLeavesPortsOfServicesLeavingTheGatewayInPlace() {
        // 改离网关方式：发布前不摘 listener —— 发布失败时线上旧版本的路由还要用它（M6）
        PlatformAppExecution e = execution(Map.of("api", svc(null)));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc(null))));
        when(ports.activeOfApp("app1")).thenReturn(List.of(held("api")));

        pipeline.check(e);

        verify(ports, never()).release(anyString(), anyString());
        verify(sync, never()).syncReleasing(anyString(), anyString(), any(), any());
    }

    @Test
    void afterReleaseReleasesPortsNoLongerExposedThroughTheGateway() {
        PlatformAppExecution e = execution(Map.of("api", svc(null)));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc(null))));
        when(ports.activeOfApp("app1")).thenReturn(List.of(held("api")));
        runReleaseCallback();

        pipeline.afterRelease(e);

        verify(ports).release("app1", "api");
        verify(sync).syncReleasing(eq("c1"), eq("demo"), any(), any());
    }

    @Test
    void afterReleaseKeepsPortOfAServiceSavedAsGatewayButNotSelected() {
        PlatformAppExecution e = execution(Map.of("api", svc(null)));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("gateway-http"))));
        when(ports.activeOfApp("app1")).thenReturn(List.of(held("api")));

        pipeline.afterRelease(e);

        verify(ports, never()).release(anyString(), anyString());
        verify(sync, never()).syncReleasing(anyString(), anyString(), any(), any());
    }

    @Test
    void afterReleaseKeepsPortsWhenSyncFails() {
        // 发布已成功，不因此失败；端口保留，下次成功发布再放
        PlatformAppExecution e = execution(Map.of("api", svc(null)));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc(null))));
        when(ports.activeOfApp("app1")).thenReturn(List.of(held("api")));
        doThrow(new RuntimeException("集群不可达"))
                .when(sync).syncReleasing(eq("c1"), eq("demo"), any(), any());

        pipeline.afterRelease(e);

        verify(ports, never()).release(anyString(), anyString());
    }

    private static PlatformIngressPort held(String key) {
        PlatformIngressPort p = new PlatformIngressPort();
        p.setAppId("app1");
        p.setServiceKey(key);
        p.setPort(20001);
        return p;
    }

    /** sync 是 mock：让它像真的一样在下发成功后执行释放回调 */
    private void runReleaseCallback() {
        doAnswer(inv -> {
            inv.<Runnable>getArgument(3).run();
            return null;
        }).when(sync).syncReleasing(anyString(), anyString(), any(), any());
    }

    @Test
    void precheckKeepsPortOfAServiceSavedAsGatewayButNotSelected() {
        // 期望配置是网关方式、只是这次没勾选它：快照里仍是旧配置，端口不能被释放
        PlatformAppExecution e = execution(Map.of("api", svc(null)));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("gateway-http"))));
        PlatformIngressPort held = new PlatformIngressPort();
        held.setAppId("app1");
        held.setServiceKey("api");
        held.setPort(20001);
        when(ports.activeOfApp("app1")).thenReturn(List.of(held));

        pipeline.check(e);

        verify(ports, never()).release(anyString(), anyString());
    }

    @Test
    void precheckSkipsSyncForAppsWithoutGateway() {
        PlatformAppExecution e = execution(Map.of("api", svc("nodeport")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("nodeport"))));

        pipeline.check(e);

        verify(sync, never()).syncAllocating(anyString(), anyString(), any(), any());
    }

    @Test
    void afterOfflineReleasesPortsAndSyncs() {
        PlatformAppExecution e = execution(Map.of());
        runReleaseCallback();

        pipeline.afterOffline(e);

        verify(ports).releaseApp("app1");
        verify(sync).syncReleasing(eq("c1"), eq("demo"), any(), any());
    }

    @Test
    void afterOfflineKeepsPortsWhenSyncFails() {
        // 下线已成功，不因此失败；端口保留（listener 还在），再上线复用、删应用时再放
        PlatformAppExecution e = execution(Map.of());
        doThrow(new RuntimeException("集群不可达"))
                .when(sync).syncReleasing(eq("c1"), eq("demo"), any(), any());

        pipeline.afterOffline(e);

        verify(ports, never()).releaseApp("app1");
    }

    private static AppNodeDTO nodeOf(AppRenderRequestDTO req, String key) {
        return req.getSpec().getNodes().stream().filter(n -> key.equals(n.getKey())).findFirst().orElse(null);
    }

    @Test
    @SuppressWarnings("unchecked")
    void canaryServiceRendersAnExtraNodeAndWeightedRoute() {
        when(ports.portOf("app1", "api")).thenReturn(20003);
        Map<String, Object> stable = svc("gateway-http");
        stable.put("replicas", 3);
        stable.put("gpuSpecId", "a100-80gb");
        stable.put("gpuCards", 2);
        stable.put("autoscalingEnabled", true);
        Map<String, Object> canaryDesired = new LinkedHashMap<>(stable);
        canaryDesired.put("gpuSpecId", "geforce-rtx-4090-24gb");
        canaryDesired.put("gpuCards", 1);
        canaryDesired.put("imageTag", "2");
        Map<String, Object> api = AppCanary.with(stable,
                new AppCanary.Spec(canaryDesired, 1, 20,
                        new AppCanary.Header("x-canary", "true")));

        AppRenderRequestDTO req = pipeline.buildRequest(app, 3, new AppSnapshot(Map.of("api", api), List.of()));

        assertThat(req.getSpec().getNodes()).extracting(AppNodeDTO::getKey).containsExactly("api", "api-canary");
        Map<String, Object> c = nodeOf(req, "api-canary").getParams();
        assertThat((String) c.get("image")).endsWith(":2");
        assertThat(c).containsEntry("replicas", 1).containsEntry("autoscalingEnabled", false)
                .containsEntry("expose", "none").doesNotContainKey("route").doesNotContainKey("nodePort")
                .doesNotContainKey("canary");
        Map<String, Object> s = nodeOf(req, "api").getParams();
        assertThat(s).doesNotContainKey("canary").containsEntry("gpuSpecId", "a100-80gb").containsEntry("gpuCards", 2);
        assertThat(c).containsEntry("gpuSpecId", "geforce-rtx-4090-24gb").containsEntry("gpuCards", 1);
        Map<String, Object> rc = (Map<String, Object>) ((Map<String, Object>) s.get("route")).get("canary");
        assertThat(rc).containsEntry("weight", 20).containsEntry("service", "shop-api-canary")
                .containsEntry("header", Map.of("name", "x-canary", "value", "true"));
        assertThat(req.getInjectByNode()).containsKeys("api", "api-canary");
    }

    @Test
    @SuppressWarnings("unchecked")
    void canaryNodeInheritsSchedulingAndVolumes() {
        when(ports.portOf("app1", "api")).thenReturn(20003);
        Map<String, Object> stable = svc("gateway-http");
        stable.put("nodeSelector", Map.of("disk", "ssd"));
        stable.put("tolerations", List.of(Map.of("key", "dedicated", "operator", "Exists", "effect", "NoSchedule")));
        stable.put("volumes", List.of(Map.of("name", "cache", "type", "emptyDir", "emptyDir", Map.of())));
        stable.put("volumeMounts", List.of(Map.of("name", "cache", "mountPath", "/cache", "readOnly", true)));
        Map<String, Object> canaryDesired = new LinkedHashMap<>(stable);
        canaryDesired.put("imageTag", "2");
        Map<String, Object> api = AppCanary.with(stable,
                new AppCanary.Spec(canaryDesired, 1, 20, null));

        AppRenderRequestDTO req = pipeline.buildRequest(app, 3, new AppSnapshot(Map.of("api", api), List.of()));

        // 灰度版本与线上版本走同一条 node()：调度与额外卷两边都要带上，否则灰度 Pod 可能落到别的节点 / 挂不到卷
        for (String key : List.of("api", "api-canary")) {
            Map<String, Object> p = nodeOf(req, key).getParams();
            assertThat(p).containsEntry("nodeSelector", Map.of("disk", "ssd"));
            assertThat((List<Map<String, Object>>) p.get("tolerations"))
                    .singleElement().satisfies(t -> assertThat(t)
                            .containsEntry("key", "dedicated").containsEntry("operator", "Exists"));
            assertThat((List<Map<String, Object>>) p.get("podVolumes"))
                    .singleElement().satisfies(v -> assertThat(v).containsEntry("name", "cache").containsKey("emptyDir"));
            assertThat((List<Map<String, Object>>) p.get("podVolumeMounts"))
                    .singleElement().satisfies(m -> assertThat(m)
                            .containsEntry("mountPath", "/cache").containsEntry("readOnly", true));
        }
    }

    @Test
    void serviceWithoutCanaryRendersExactlyAsBefore() {
        when(ports.portOf("app1", "api")).thenReturn(20003);

        AppRenderRequestDTO req = pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", svc("gateway-http")), List.of()));

        assertThat(req.getSpec().getNodes()).hasSize(1);
        assertThat(req.getSpec().getNodes().get(0).getParams().get("route")).isEqualTo(Map.of(
                "kind", "http", "parentName", "platform-ingress", "sectionName", "p20003"));
    }

    @Test
    void ingressReconcileIgnoresCanaryNodes() {
        Map<String, Object> stable = svc("gateway-http");
        Map<String, Object> api = AppCanary.with(stable,
                new AppCanary.Spec(new LinkedHashMap<>(stable), 1, 10, null));
        PlatformAppExecution e = execution(Map.of("api", api));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", stable)));
        when(ports.portOf("app1", "api")).thenReturn(null);

        pipeline.check(e);

        verify(ports).allocate("c1", "demo", "app1", "api", "HTTP", POOL);
        verify(ports, never()).allocate(any(), any(), any(), eq("api-canary"), any(), any());
    }

    // ---------- 内部灰度（2026-11-09） ----------

    private static final Map<String, Object> L7 = Map.of("mesh", Map.of("mode", "l7", "waypoint", "wp"));

    private static Map<String, Object> inCanary(Map<String, Object> stable, boolean external) {
        Map<String, Object> canaryDesired = new LinkedHashMap<>(stable);
        canaryDesired.put("imageTag", "2");
        return AppCanary.with(stable, new AppCanary.Spec(
                canaryDesired, 1, 20, new AppCanary.Header("x-canary", "true"), external));
    }

    @Test
    @SuppressWarnings("unchecked")
    void l7CanaryAddsMeshRouteOnStableNode() {
        AppRenderRequestDTO req = pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", inCanary(svc(null), false)), List.of(), L7));

        Map<String, Object> s = nodeOf(req, "api").getParams();
        assertThat(s).doesNotContainKey("route");
        Map<String, Object> mr = (Map<String, Object>) s.get("meshRoute");
        assertThat(mr).containsEntry("kind", "http");
        assertThat((Map<String, Object>) mr.get("canary")).containsEntry("service", "shop-api-canary")
                .containsEntry("weight", 20).containsEntry("header", Map.of("name", "x-canary", "value", "true"));
        assertThat(nodeOf(req, "api-canary").getParams()).doesNotContainKey("meshRoute");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonL7CanaryHasNoMeshRoute() {
        when(ports.portOf("app1", "api")).thenReturn(20003);
        AppRenderRequestDTO req = pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", inCanary(svc("gateway-http"), true)), List.of(), Map.of()));

        Map<String, Object> s = nodeOf(req, "api").getParams();
        assertThat(s).doesNotContainKey("meshRoute");
        assertThat((Map<String, Object>) s.get("route")).containsKey("canary");
    }

    @Test
    @SuppressWarnings("unchecked")
    void externalFalseKeepsGatewayRoutePlain() {
        when(ports.portOf("app1", "api")).thenReturn(20003);
        AppRenderRequestDTO req = pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", inCanary(svc("gateway-http"), false)), List.of(), L7));

        Map<String, Object> s = nodeOf(req, "api").getParams();
        assertThat(s.get("route")).isEqualTo(Map.of(
                "kind", "http", "parentName", "platform-ingress", "sectionName", "p20003"));
        assertThat(s).containsKey("meshRoute");
    }

    @Test
    void tcpServicesCarryProtocolParamHttpDoNot() {
        when(ports.portOf("app1", "a")).thenReturn(20004);
        Map<String, Object> b = svc(null);
        b.put("probeType", "tcp");
        AppRenderRequestDTO req = pipeline.buildRequest(app, 3, new AppSnapshot(
                Map.of("a", svc("gateway-tcp"), "b", b, "c", svc(null)), List.of()));

        assertThat(nodeOf(req, "a").getParams()).containsEntry("protocol", "tcp");
        assertThat(nodeOf(req, "b").getParams()).containsEntry("protocol", "tcp");
        assertThat(nodeOf(req, "c").getParams()).doesNotContainKey("protocol");
    }

    @Test
    void noCanaryNoMeshRouteEvenWithL7() {
        AppRenderRequestDTO req = pipeline.buildRequest(app, 3,
                new AppSnapshot(Map.of("api", svc(null)), List.of(), L7));
        assertThat(req.getSpec().getNodes()).allSatisfy(n -> assertThat(n.getParams()).doesNotContainKey("meshRoute"));
    }
}

package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppNodeDTO;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppObjectStatusDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.common.models.app.AppStatusResultDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.pipeline.PipelineImageArtifact;
import com.coding.common.security.AuthContext;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppCopyMapper;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformApplicationReferenceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppCopy;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppPending;
import com.coding.platformapi.app.AppPromotionPlan;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.AppOverviewView;
import com.coding.platformapi.models.AppReleasePreviewView;
import com.coding.platformapi.models.AppReleaseRequest;
import com.coding.platformapi.models.AppReleaseRequest.BuildArtifact;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证发布任务的执行归属和状态管理。 */
class AppReleaseServiceTest {

    static final ObjectMapper JSON = JsonMapper.builder().build();

    private PlatformApplicationMapper apps;
    private PlatformAppServiceMapper services;
    private PlatformAppDependencyMapper depRows;
    private PlatformAppReleaseMapper releases;
    private PlatformAppExecutionMapper executions;
    private MiddlewareService middleware;
    private AppReleaseExecutor executor;
    private ApplicationDeployCredentials credentials;
    private K8sAppClient client;
    private AppReleaseService service;
    private final ReleaseArtifactLookup artifactLookup = mock(ReleaseArtifactLookup.class);
    private AppReleasePipeline pipeline;
    private final RestrictedResourceAccess access = mock(RestrictedResourceAccess.class);
    private final NodePortAllocator nodePorts = mock(NodePortAllocator.class);
    private PlatformApplication app;
    private AppImageUpdates imageUpdates;
    private ClusterComponentService componentFlags;
    private IngressPortService ingressPorts;
    private PlatformAppCopyMapper copies;
    private AppCopyBindings copyBindings;

    @BeforeEach
    void setUp() {
        apps = mock(PlatformApplicationMapper.class);
        services = mock(PlatformAppServiceMapper.class);
        depRows = mock(PlatformAppDependencyMapper.class);
        releases = mock(PlatformAppReleaseMapper.class);
        executions = mock(PlatformAppExecutionMapper.class);
        middleware = mock(MiddlewareService.class);
        executor = mock(AppReleaseExecutor.class);
        credentials = new ApplicationDeployCredentials();
        client = mock(K8sAppClient.class);
        AppDependencyService dependencies = new AppDependencyService(apps, services, depRows, releases, executions,
                mock(PlatformMiddlewareInstanceMapper.class),
                mock(PlatformApplicationReferenceMapper.class), middleware, client, mock(AppCopyBindings.class),
                Runnable::run, Mockito.mock(AppExecutionAuthorization.class));
        imageUpdates = mock(AppImageUpdates.class);
        componentFlags = mock(ClusterComponentService.class);
        when(componentFlags.flags(any())).thenReturn(Map.of());
        pipeline = new AppReleasePipeline(apps, releases, dependencies, services,
                mock(IngressPortService.class), mock(IngressListenerSync.class),
                new AppControlPlaneGuard(mock(AuthContext.class), access), new AppVolumeGuard(access), nodePorts);
        ingressPorts = mock(IngressPortService.class);
        copies = mock(PlatformAppCopyMapper.class);
        copyBindings = new AppCopyBindings(copies, apps, services, depRows,
                mock(PlatformMiddlewareInstanceMapper.class), mock(AppVolumeGuard.class));
        service = new AppReleaseService(apps, services, depRows, releases, executions, dependencies,
                pipeline, executor, credentials, new AppExecutionLease("test-instance"), client, imageUpdates,
                mock(PlatformTransactionManager.class),
                new AppFeatureGate(new ComponentFeatureGuard(componentFlags), componentFlags, mock(GatewayService.class),
                        mock(StorageClassService.class)),
                ingressPorts, copyBindings, artifactLookup);
        app = new PlatformApplication();
        app.setId("app1");
        app.setTenantId("t1");
        app.setClusterId("c1");
        app.setNamespace("demo");
        app.setSlug("shop");
        app.setLiveReleaseNo(0);
        when(apps.selectById("app1")).thenReturn(app);
        when(apps.selectAccessibleById("app1", "t1")).thenReturn(app);
        when(apps.selectByIdForUpdate("app1")).thenReturn(app);
        when(depRows.selectByApp("app1")).thenReturn(List.of());
        when(services.selectByApp("app1")).thenReturn(List.of());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer tok");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        AppRenderResultDTO rendered = new AppRenderResultDTO();
        rendered.setManifest("---");
        rendered.setObjects(List.of());
        rendered.setProblems(List.of());
        when(client.render(any())).thenReturn(rendered);
    }

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    static Map<String, Object> svc(String tag, String... envRows) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("imageRepo", "harbor.local/demo/x");
        m.put("imageTag", tag);
        m.put("port", 8080);
        m.put("replicas", 1);
        List<Map<String, Object>> env = new ArrayList<>();
        for (int i = 0; i + 1 < envRows.length; i += 2) {
            env.add(Map.of("name", envRows[i], "kind", "LITERAL", "value", envRows[i + 1]));
        }
        m.put("env", env);
        return m;
    }

    private PlatformAppService row(String key, Map<String, Object> desired, boolean pendingDelete) {
        PlatformAppService s = new PlatformAppService();
        s.setId((long) key.hashCode());
        s.setAppId("app1");
        s.setServiceKey(key);
        s.setDesiredJson(JSON.writeValueAsString(desired));
        s.setPendingDelete(pendingDelete);
        s.setVersion(1);
        return s;
    }

    private void live(int no, Map<String, Map<String, Object>> liveServices) {
        app.setLiveReleaseNo(no);
        PlatformAppRelease r = new PlatformAppRelease();
        r.setReleaseNo(no);
        r.setSnapshotJson(JSON.writeValueAsString(Map.of("services", liveServices, "dependencies", List.of())));
        r.setObjectsJson("[]");
        when(releases.selectByNo("app1", no)).thenReturn(r);
    }

    private String createdSnapshot() {
        return createdRelease().getSnapshotJson();
    }

    private PlatformAppRelease createdRelease() {
        ArgumentCaptor<PlatformAppRelease> cap = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(cap.capture());
        return cap.getValue();
    }

    /** 创建执行时就把归属和租约写进行里：只有本进程有这个执行的凭据，别的实例不该来抢。 */
    @Test
    void createdExecutionIsOwnedByThisInstanceWithALease() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        when(services.selectByKey("app1", "api")).thenReturn(row("api", svc("1"), false));
        when(services.updateWithVersion(any())).thenReturn(1);

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");

        ArgumentCaptor<PlatformAppExecution> cap = ArgumentCaptor.forClass(PlatformAppExecution.class);
        verify(executions).insert(cap.capture());
        PlatformAppExecution e = cap.getValue();
        assertThat(e.getOwnerId()).isEqualTo("test-instance");
        assertThat(e.getLeaseUntil().getTime() - e.getStartedAt().getTime())
                .isEqualTo(AppExecutionLease.LEASE_MILLIS);
    }

    @Test
    void archivedDigestIsPinnedToTheServiceAndBoundToTheTenant() {
        PipelineRunService runs = mock(PipelineRunService.class);
        ReflectionTestUtils.setField(service, "runs", runs);
        PlatformPipelineRun run = new PlatformPipelineRun();
        run.setRunName("build-1");
        run.setPipelineId("pipeline");
        run.setStatus("SUCCEEDED");
        run.setClusterId("c1");
        run.setNamespace("demo");
        run.setTenantId("other");
        String digest = "sha256:" + "a".repeat(64);
        run.setArtifactsJson(JSON.writeValueAsString(List.of(Map.of("nodeName","push","image","harbor.local/demo/x:main","digest",digest))));
        when(runs.get("build-1")).thenReturn(run);
        BuildArtifact artifact = new AppReleaseRequest.BuildArtifact("build-1","push","api");
        PlatformAppService target = row("api",svc("1"),false);
        when(services.selectByApp("app1")).thenReturn(List.of(target));
        when(services.selectByKey("app1","api")).thenReturn(target);
        when(services.updateWithVersion(any())).thenReturn(1);
        assertThatThrownBy(() -> service.preview("app1",List.of("api"),Map.of(),"t1",artifact)).isInstanceOf(RuntimeException.class);
        run.setTenantId("t1");
        String archivedImage = "harbor.local/demo/x:main@" + digest;
        run.setCanvasJson("""
                {"nodes":[{"id":"repo"},{"id":"compile"},{"id":"push"},{"id":"other"}],
                 "edges":[{"from":"repo","to":"compile"},{"from":"compile","to":"push"}]}
                """);
        String message = "修复批量发布\n\n" + "保留完整正文。".repeat(95);
        String sha = "1".repeat(40);
        run.setSourceJson(JSON.writeValueAsString(List.of(
                Map.of("nodeId","other","sha","2".repeat(40),"message","无关仓库"),
                Map.of("nodeId","repo","sha",sha,"message",message))));
        AppReleasePreviewView preview = service.preview("app1", List.of("api"), Map.of(), "t1", artifact);
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.commitMessages()).singleElement().satisfies(commit -> {
            assertThat(commit.sha()).isEqualTo(sha);
            assertThat(commit.message()).isEqualTo(message);
        });
        assertThat(preview.changes()).singleElement().satisfies(change -> assertThat(change.toImage()).isEqualTo(archivedImage));
        ArgumentCaptor<AppRenderRequestDTO> render = ArgumentCaptor.forClass(AppRenderRequestDTO.class);
        verify(client).render(render.capture());
        assertThat(render.getValue().getSpec().getNodes().getFirst().getParams()).containsEntry("image", archivedImage);
        service.create("app1",List.of("api"),Map.of(),"  请验证批量发布  ","bob","t1",artifact);
        PlatformAppRelease release = createdRelease();
        assertThat(release.getNote()).isEqualTo("[1111111] " + message + "\n\n补充说明\n请验证批量发布");
        Map<String, Object> snapshot = AppSnapshot.parse(release.getSnapshotJson()).services().get("api");
        assertThat(snapshot).containsEntry("imageTag", "main@" + digest);
        assertThat(AppPromotionPlan.digest(snapshot)).isEqualTo(digest);
        assertThat(snapshot.get("buildSource")).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsEntry("runName", "build-1").containsEntry("nodeName", "push").containsEntry("commits", List.of(sha));
    }

    @Test
    void recommendedDigestUsesVerifiedArchiveEvenWithoutAnExplicitBuildArtifact() {
        PlatformPipelineRun run = new PlatformPipelineRun();
        run.setRunName("build-2");
        run.setCanvasJson("""
                {"nodes":[{"id":"repo"},{"id":"push"}],"edges":[{"from":"repo","to":"push"}]}
                """);
        run.setSourceJson(JSON.writeValueAsString(List.of(
                Map.of("nodeId","repo","sha","b".repeat(40),"subject","修复超时"))));
        String tag = "main@sha256:" + "a".repeat(64);
        PlatformAppService target = row("api", svc("1"), false);
        when(services.selectByApp("app1")).thenReturn(List.of(target));
        when(services.updateWithVersion(any())).thenReturn(1);
        Map<String, String> pinned = Map.of("api", "harbor.local/demo/x:" + tag);
        when(artifactLookup.find(app, pinned)).thenReturn(Map.of("api", new ReleaseArtifactLookup.Match(run, "push")));
        AppReleasePreviewView preview = service.preview("app1", List.of("api"), Map.of("api", tag), "t1");
        assertThat(preview.commitMessages()).singleElement().satisfies(c -> assertThat(c.message()).isEqualTo("修复超时"));
        service.create("app1", List.of("api"), Map.of("api", tag), null, "bob", "t1");
        assertThat(createdRelease().getNote()).isEqualTo("[bbbbbbb] 修复超时");
        verify(artifactLookup, times(2)).find(app, pinned);
    }

    @Test
    void unpinnedImageDoesNotInventCommitInformationAndSupplementIsLimitedSeparately() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("main"), false)));
        assertThat(service.preview("app1", List.of("api"), Map.of(), "t1").commitMessages()).isEmpty();
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), "a".repeat(513), "bob", "t1"))
                .hasMessageContaining("512");
        service.create("app1", List.of("api"), Map.of(), "正常配置变更", "bob", "t1");
        assertThat(createdRelease().getNote()).isEqualTo("正常配置变更");
        Mockito.verifyNoInteractions(artifactLookup);
    }

    /** 归档查询只包含实际换过摘要的已选镜像，提交说明按用户勾选顺序展示。 */
    @Test
    void includedCommitsFollowSelectionAndIgnoreUnchangedDeletedAndUnselectedImages() {
        String first = "main@sha256:" + "a".repeat(64);
        String second = "main@sha256:" + "b".repeat(64);
        live(1, Map.of("keep", svc(first), "old", svc(second)));
        Map<String, Object> scaled = svc(first);
        scaled.put("replicas", 2);
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc(first), false), row("web", svc(second), false),
                row("keep", scaled, false), row("old", svc(second), true), row("draft", svc(second), false)));
        Map<String, String> pinned = Map.of(
                "api", "harbor.local/demo/x:" + first, "web", "harbor.local/demo/x:" + second);
        // 让归档返回顺序与勾选顺序相反，避免依赖 Map 遍历顺序。
        Map<String, ReleaseArtifactLookup.Match> matches = new LinkedHashMap<>();
        matches.put("api", archivedCommit("api", "a".repeat(40)));
        matches.put("web", archivedCommit("web", "b".repeat(40)));
        when(artifactLookup.find(app, pinned)).thenReturn(matches);
        List<String> selected = List.of("web", "keep", "old", "api");

        AppReleasePreviewView preview = service.preview("app1", selected, Map.of(), "t1");
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.commitMessages()).extracting(AppReleasePreviewView.CommitMessage::message)
                .containsExactly("web", "api");
        service.create("app1", selected, Map.of(), null, "bob", "t1");
        assertThat(createdRelease().getNote()).isEqualTo("[bbbbbbb] web\n\n[aaaaaaa] api");
        verify(artifactLookup, times(2)).find(app, pinned);
    }

    /** 为归档构造一条从源码节点到镜像节点的路径，让发布说明能核对提交来源。 */
    private static ReleaseArtifactLookup.Match archivedCommit(String name, String sha) {
        PlatformPipelineRun run = new PlatformPipelineRun();
        run.setRunName("build-" + name);
        run.setCanvasJson("""
                {"nodes":[{"id":"repo"},{"id":"push"}],"edges":[{"from":"repo","to":"push"}]}
                """);
        run.setSourceJson(JSON.writeValueAsString(List.of(Map.of("nodeId", "repo", "sha", sha, "message", name))));
        return new ReleaseArtifactLookup.Match(run, "push");
    }

    /** 必须补选的服务单独返回，不是阻断提交说明查询的表单错误。 */
    @Test
    void previewCanShowPinnedCommitWhileAnotherServiceStillNeedsSelection() {
        String tag = "main@sha256:" + "a".repeat(64);
        Map<String, Object> web = svc(tag, "BACKEND", "${api.url}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("web", web, false), row("api", svc("1"), false)));
        Map<String, String> pinned = Map.of("web", "harbor.local/demo/x:" + tag);
        when(artifactLookup.find(app, pinned)).thenReturn(Map.of("web", archivedCommit("web", "a".repeat(40))));

        AppReleasePreviewView preview = service.preview("app1", List.of("web"), Map.of(), "t1");
        assertThat(preview.requiredKeys()).containsExactly("api");
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.commitMessages()).extracting(AppReleasePreviewView.CommitMessage::message)
                .containsExactly("web");
        verify(client, never()).render(any());
    }

    @Test
    void automaticDeploymentChecksTheLiveServiceAndOnlyChangesItsImage() {
        PipelineRunService runs = mock(PipelineRunService.class);
        ReflectionTestUtils.setField(service, "runs", runs);
        PlatformPipelineRun run = new PlatformPipelineRun();
        run.setRunName("build");
        run.setPipelineId("pipeline");
        run.setStatus("SUCCEEDED");
        run.setClusterId("c1");
        run.setNamespace("demo");
        run.setTenantId("t1");
        when(runs.get("build")).thenReturn(run);
        String digest = "sha256:" + "a".repeat(64);
        String image = "harbor.local/demo/x:main";
        BuildArtifact artifact = new BuildArtifact("build","push","api");
        PlatformAppService target = row("api", svc("1"), false);
        when(services.selectByApp("app1")).thenReturn(List.of(target, row("other", svc("draft"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);
        when(executions.insert(any())).thenAnswer(call -> {
            call.getArgument(0, PlatformAppExecution.class).setId(32L);
            return 1;
        });
        live(1, Map.of("api", svc("1"), "other", svc("live")));
        assertThatThrownBy(() -> service.checkAutomaticTargets(app, Map.of("api", "wrong"))).hasMessageContaining("仓库");
        assertThat(service.checkAutomaticTargets(app, Map.of("api", "harbor.local/demo/x"))).isEqualTo(1);
        ArrayList<Long> linked = new ArrayList<Long>();
        AppReleaseService.AutomaticRelease automatic = new AppReleaseService.AutomaticRelease(1, null, linked::add);
        Runnable submit = () -> K8sServerGateway.runAs("Bearer delegated", () ->
                service.createAutomatic("app1", "alice", "t1", List.of(artifact), automatic));
        run.setArtifactsJson(JSON.writeValueAsString(List.of(Map.of("nodeName","push","image",image,"digest",""))));
        assertThatThrownBy(submit::run).hasMessageContaining("摘要");
        run.setArtifactsJson(JSON.writeValueAsString(List.of(Map.of("nodeName","push","image",image,"digest",digest))));
        app.setLiveReleaseNo(2);
        assertThatThrownBy(submit::run).hasMessageContaining("线上版本");
        app.setLiveReleaseNo(1);
        target.setDesiredJson(JSON.writeValueAsString(svc("1", "DRAFT", "yes")));
        assertThatThrownBy(submit::run).hasMessageContaining("待发布改动");
        assertThat(linked).isEmpty();
        target.setDesiredJson(JSON.writeValueAsString(svc("1")));
        submit.run();
        assertThat(linked).containsExactly(32L);
        assertThat(credentials.getExecution(32L)).isEqualTo("Bearer delegated");
        Map<String, Map<String, Object>> snapshot = AppSnapshot.parse(createdSnapshot()).services();
        assertThat(snapshot.get("other")).isEqualTo(svc("live"));
        assertThat(snapshot.get("api")).containsEntry("imageTag", "main@" + digest);
        assertThat(AppPending.changedFields(svc("1"), snapshot.get("api")))
                .containsExactlyInAnyOrder("imageTag", "buildSource");
    }

    /**
     * 关联测试中的流水线运行、目标服务、仓库记录和镜像。
     *
     * @param run 测试用流水线运行
     * @param targets 目标服务及构建节点
     * @param repositories 仓库映射
     * @param rows 服务记录
     * @param images 镜像产物映射
     */
    private record Batch(PlatformPipelineRun run, List<BuildArtifact> targets, Map<String, String> repositories,
                         List<PlatformAppService> rows, Map<String, PipelineImageArtifact> images) {}

    private Batch fiveServices() {
        PipelineRunService runs = mock(PipelineRunService.class);
        ReflectionTestUtils.setField(service, "runs", runs);
        PlatformPipelineRun run = new PlatformPipelineRun();
        run.setRunName("batch");
        run.setPipelineId("pipeline");
        run.setStatus("SUCCEEDED");
        run.setClusterId("c1");
        run.setNamespace("demo");
        run.setTenantId("t1");
        run.setSourceJson("[{\"sha\":\"commit\"}]");
        when(runs.get("batch")).thenReturn(run);
        LinkedHashMap<String, String> repositories = new LinkedHashMap<String, String>();
        ArrayList<BuildArtifact> targets = new ArrayList<BuildArtifact>();
        ArrayList<PlatformAppService> rows = new ArrayList<PlatformAppService>();
        LinkedHashMap<String, PipelineImageArtifact> images = new LinkedHashMap<String, PipelineImageArtifact>();
        LinkedHashMap<String, Map<String, Object>> online = new LinkedHashMap<String, Map<String, Object>>();
        for (int i = 1; i <= 5; i++) {
            int source = i == 2 ? 1 : i;  // 两个服务使用同一个构建产物
            String key = "svc-" + i;
            String node = "push-" + source;
            String repo = "harbor.local/demo/repo-" + source;
            targets.add(new BuildArtifact("batch", node, key));
            repositories.put(key, repo);
            Map<String, Object> current = svc("old");
            current.put("imageRepo", repo);
            online.put(key, current);
            rows.add(row(key, current, false));
            images.put(node, new PipelineImageArtifact(node, repo + ":new-" + source,
                    "sha256:" + String.valueOf(source).repeat(64)));
        }
        run.setArtifactsJson(JSON.writeValueAsString(images.values()));
        when(services.selectByApp("app1")).thenReturn(rows);
        when(services.updateWithVersion(any())).thenReturn(1);
        when(executions.insert(any())).thenAnswer(call -> {
            call.getArgument(0, PlatformAppExecution.class).setId(73L);
            return 1;
        });
        live(3, online);
        return new Batch(run, targets, repositories, rows, images);
    }

    /** 老服务未显式保存副本数。自动部署要校验替换镜像后的配置，但不能将表单默认值写回草稿或快照。 */
    @Test
    void automaticImageChangePreservesOmittedLegacyFields() {
        Batch batch = fiveServices();
        PlatformAppService saved = batch.rows().getFirst();
        Map<String, Object> legacy = AppSnapshot.parseMap(saved.getDesiredJson());
        legacy.remove("replicas");
        String original = JSON.writeValueAsString(legacy);
        saved.setDesiredJson(original);
        live(3, Map.of("svc-1", legacy));
        when(services.selectByApp("app1")).thenReturn(List.of(saved));

        // 用同一份旧配置作为线上版本和草稿，避免把本次镜像变化当成已有待发布改动。
        List<BuildArtifact> targets = List.of(batch.targets().getFirst());
        AppReleaseService.AutomaticRelease automatic = new AppReleaseService.AutomaticRelease(3, null, id -> {});
        K8sServerGateway.runAs("Bearer delegated",
                () -> service.createAutomatic("app1", "alice", "t1", targets, automatic));

        ArgumentCaptor<PlatformAppService> updates = ArgumentCaptor.forClass(PlatformAppService.class);
        verify(services).updateWithVersion(updates.capture());
        Map<String, Object> updated = AppSnapshot.parseMap(updates.getValue().getDesiredJson());
        assertThat(AppPending.changedFields(legacy, updated)).containsExactlyInAnyOrder("imageTag", "buildSource");
        assertThat(saved.getDesiredJson()).isEqualTo(original);
        AppSnapshot next = AppSnapshot.parse(createdSnapshot());
        assertThat(next.services().get("svc-1")).isEqualTo(updated);
    }

    @Test
    void automaticDeploymentChecksTheActorBeforeReusingAnExistingHostPath() {
        Batch batch = fiveServices();
        PlatformAppService server = batch.rows().getFirst();
        Map<String, Object> desired = AppSnapshot.parseMap(server.getDesiredJson());
        // 线上和草稿均有同一挂载。本次构建只更新镜像。
        desired.put("volumes", List.of(Map.of("name", "movie-data", "type", "hostPath",
                "hostPath", Map.of("path", "/movie", "type", "Directory"))));
        server.setDesiredJson(JSON.writeValueAsString(desired));
        live(3, Map.of("svc-1", desired));
        when(services.selectByApp("app1")).thenReturn(List.of(server));
        List<BuildArtifact> targets = List.of(batch.targets().getFirst());
        AppReleaseService.AutomaticRelease automatic = new AppReleaseService.AutomaticRelease(3, null, id -> {});
        Runnable publish = () -> K8sServerGateway.runAs("Bearer delegated",
                () -> service.createAutomatic("app1", "alice", "t1", targets, automatic));

        // 普通触发者不能继承原发布人的权限，拒绝时不能落执行记录。
        assertThatThrownBy(publish::run).hasMessageContaining("volumes[movie-data].hostPath");
        verify(executions, never()).insert(any());
        // 管理员切入租户后可以沿用挂载，快照中的路径须保持不变。
        when(access.canManage()).thenReturn(true);
        publish.run();
        AppSnapshot next = AppSnapshot.parse(createdSnapshot());
        assertThat(next.services().get("svc-1")).containsEntry("volumes", desired.get("volumes"));
    }

    @Test
    void automaticDeploymentRechecksSchedulingEvenWhenOnlyTheImageChanges() {
        Batch batch = fiveServices();
        LinkedHashMap<String, Map<String, Object>> online = new LinkedHashMap<String, Map<String, Object>>();
        for (PlatformAppService row : batch.rows()) {
            Map<String, Object> desired = AppSnapshot.parseMap(row.getDesiredJson());
            if ("svc-2".equals(row.getServiceKey())) {
                desired.put("tolerations", List.of(Map.of("operator", "Exists", "key", "")));
                row.setDesiredJson(JSON.writeValueAsString(desired));
            }
            online.put(row.getServiceKey(), desired);
        }
        live(3, online);
        Runnable publish = () -> K8sServerGateway.runAs("Bearer delegated", () ->
                service.createAutomatic("app1", "alice", "t1", batch.targets(),
                        new AppReleaseService.AutomaticRelease(3, null, id -> {})));
        assertThatThrownBy(publish::run).hasMessageContaining("svc-2").hasMessageContaining("控制面");
        verify(executions, never()).insert(any());
        when(access.canManage()).thenReturn(true);
        publish.run();
        verify(executions).insert(any());
    }

    @Test
    void automaticDeploymentCombinesDistinctCommitsOnceAndPreservesOperatorNotes() {
        Batch batch = fiveServices();
        batch.run().setCanvasJson("""
                {"nodes":[{"id":"a"},{"id":"b"},{"id":"push-1"},{"id":"push-3"},{"id":"push-4"},{"id":"push-5"}],
                 "edges":[{"from":"a","to":"push-1"},{"from":"a","to":"push-3"},
                          {"from":"b","to":"push-4"},{"from":"b","to":"push-5"}]}
                """);
        batch.run().setSourceJson(JSON.writeValueAsString(List.of(
                Map.of("nodeId","a","sha","a".repeat(40),"message","更新后端"),
                Map.of("nodeId","b","sha","b".repeat(40),"message","更新前端"))));
        K8sServerGateway.runAs("Bearer delegated", () -> service.createAutomatic("app1", "alice", "t1",
                batch.targets(), new AppReleaseService.AutomaticRelease(3, "上线后检查探针", id -> {})));
        PlatformAppRelease release = createdRelease();
        assertThat(release.getNote()).isEqualTo("[aaaaaaa] 更新后端\n\n[bbbbbbb] 更新前端\n\n流水线自动部署 batch\n\n补充说明\n上线后检查探针");
        Mockito.verifyNoInteractions(artifactLookup);
    }

    @Test
    void fiveServicesShareOneReleaseAndEachKeepsItsOwnDigestAndNode() {
        Batch batch = fiveServices();
        assertThat(service.checkAutomaticTargets(app, batch.repositories())).isEqualTo(3);
        verify(services).selectByApp("app1");
        verify(releases).selectByNo("app1", 3);
        ArrayList<Long> linked = new ArrayList<Long>();
        K8sServerGateway.runAs("Bearer delegated", () -> service.createAutomatic("app1", "alice", "t1",
                batch.targets(), new AppReleaseService.AutomaticRelease(3, null, linked::add)));
        assertThat(linked).containsExactly(73L);
        verify(executions).insert(any());
        verify(services, times(5)).updateWithVersion(any());
        Map<String, Map<String, Object>> snapshot = AppSnapshot.parse(createdSnapshot()).services();
        assertThat(snapshot).hasSize(5);
        for (BuildArtifact target : batch.targets()) {
            PipelineImageArtifact image = batch.images().get(target.nodeName());
            Map<String, Object> deployed = snapshot.get(target.serviceKey());
            assertThat(deployed.get("imageRepo") + ":" + deployed.get("imageTag"))
                    .isEqualTo(image.image() + "@" + image.digest());
            assertThat(deployed.get("buildSource")).isEqualTo(Map.of("runName", "batch", "nodeName", target.nodeName(),
                    "pipelineId", "pipeline", "commits", List.of("commit")));
        }
    }

    @Test
    void oneInvalidTargetBlocksAllFiveBeforeAnyWrites() {
        Batch batch = fiveServices();
        ArrayList<Long> linked = new ArrayList<Long>();
        Runnable submit = () -> K8sServerGateway.runAs("Bearer delegated", () ->
                service.createAutomatic("app1", "alice", "t1", batch.targets(),
                        new AppReleaseService.AutomaticRelease(3, null, linked::add)));
        BuildArtifact last = batch.targets().getLast();
        batch.targets().set(4, new BuildArtifact("other", last.nodeName(), last.serviceKey()));
        assertThatThrownBy(submit::run).hasMessageContaining("同一次运行");
        batch.targets().set(4, new BuildArtifact("batch", last.nodeName(), "svc-1"));
        assertThatThrownBy(submit::run).hasMessageContaining("重复");
        batch.targets().set(4, new BuildArtifact("batch", "absent", last.serviceKey()));
        assertThatThrownBy(submit::run).hasMessageContaining("svc-5").hasMessageContaining("产物不存在");
        batch.targets().set(4, new BuildArtifact("batch", "push-1", last.serviceKey()));
        assertThatThrownBy(submit::run).hasMessageContaining("svc-5").hasMessageContaining("仓库");
        batch.targets().set(4, last);
        String archived = batch.run().getArtifactsJson();
        batch.run().setArtifactsJson(archived.replace(batch.images().get(last.nodeName()).digest(), "invalid"));
        assertThatThrownBy(submit::run).hasMessageContaining("svc-5").hasMessageContaining("摘要");
        batch.run().setArtifactsJson(archived);
        batch.rows().getLast().setDesiredJson(batch.rows().getLast().getDesiredJson().replace("old", "draft"));
        assertThatThrownBy(() -> service.checkAutomaticTargets(app, batch.repositories())).hasMessageContaining("svc-5");
        assertThatThrownBy(submit::run).hasMessageContaining("svc-5").hasMessageContaining("待发布改动");
        assertThat(linked).isEmpty();
        verify(services, never()).updateWithVersion(any());
        verify(executions, never()).insert(any());
        verify(releases, never()).insert(any());
    }

    @Test
    void releasesNeverCreateInstancesOrRunInit() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        when(services.selectByKey("app1", "api")).thenReturn(row("api", svc("1"), false));
        when(services.updateWithVersion(any())).thenReturn(1);
        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");
        service.create("app1", List.of("api"), Map.of("api", "2"), null, "bob", "t1");

        verify(middleware, never()).create(any(), any(), any());
        verify(client, never()).init(any());
    }

    /** 线上快照带一个外部依赖 ext（host=old），台账里的 ext 已改成 host=new；api 引用它，job 不引用但自己改了 tag */
    private void externalDependencyEdited() {
        app.setLiveReleaseNo(2);
        PlatformAppRelease r = new PlatformAppRelease();
        r.setReleaseNo(2);
        r.setSnapshotJson(JSON.writeValueAsString(Map.of(
                "services", Map.of("api", svc("1", "DB", "${ext.host}"), "job", svc("1")),
                "dependencies", List.of(Map.of("key", "ext", "type", "EXTERNAL",
                        "external", Map.of("protocol", "mysql", "host", "old.corp"))))));
        r.setObjectsJson("[]");
        when(releases.selectByNo("app1", 2)).thenReturn(r);
        when(releases.selectMaxNo("app1")).thenReturn(2);
        PlatformAppDependency ext = new PlatformAppDependency();
        ext.setDepKey("ext");
        ext.setType("EXTERNAL");
        ext.setExternalJson("{\"protocol\":\"mysql\",\"host\":\"new.corp\"}");
        when(depRows.selectByApp("app1")).thenReturn(List.of(ext));
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("1", "DB", "${ext.host}"), false), row("job", svc("2"), false)));
    }

    @Test
    void editedExternalDependencyMakesReferencingServicesPending() {
        externalDependencyEdited();
        AppReleasePreviewView v = service.preview("app1", List.of(), Map.of(), "t1");
        // 浏览待发布列表时没有勾选项，依赖变化只计入待发布改动。
        assertThat(v.requiredKeys()).isEmpty();
        assertThat(v.pendingKeys()).containsExactlyInAnyOrder("api", "job");
        assertThat(v.changes()).anySatisfy(c -> {
            assertThat(c.key()).isEqualTo("api");
            assertThat(c.type()).isEqualTo("CHANGED");
            assertThat(c.fields()).containsExactly("依赖 ext");
        });
        assertThat(service.overview("app1", "t1").services())
                .anySatisfy(s -> {
                    assertThat(s.key()).isEqualTo("api");
                    assertThat(s.pending()).isEqualTo("CHANGED");
                });
    }

    @Test
    void releasingAnotherServiceRequiresTheServicesUsingTheEditedDependency() {
        externalDependencyEdited();
        AppReleasePreviewView v = service.preview("app1", List.of("job"), Map.of(), "t1");
        assertThat(v.requiredKeys()).containsExactly("api");
        assertThatThrownBy(() -> service.create("app1", List.of("job"), Map.of(), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("api");
        verify(releases, never()).insert(any());
    }

    /** 复制应用允许编辑解除绑定要求。读取旧配置前必须先取得当时的要求，避免并发编辑造成错误放行。 */
    @Test
    void previewReadsCopyRequirementsBeforeLiveAndDesiredAndKeepsUncheckedTargetImages() {
        live(2, Map.of("api", svc("1"), "old", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("2"), false), row("job", svc("3"), false)));

        // 未勾选也要展示新增和修改的目标镜像，缺少草稿的线上服务按删除展示。
        AppReleasePreviewView preview = service.preview("app1", null, null, "t1");
        assertThat(preview.selectedKeys()).isEmpty();
        assertThat(preview.requiredKeys()).isEmpty();
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.pendingKeys()).containsExactly("api", "job", "old");
        assertThat(preview.changes()).extracting(AppReleasePreviewView.Change::toImage)
                .containsExactly("harbor.local/demo/x:2", "harbor.local/demo/x:3", null);
        InOrder reads = Mockito.inOrder(copies, releases, services, depRows);
        reads.verify(copies).selectByTarget("app1");
        reads.verify(releases).selectByNo("app1", 2);
        reads.verify(services).selectByApp("app1");
        reads.verify(depRows).selectByApp("app1");
        verify(client, never()).render(any());
    }

    /** 先补所选服务直接引用的新服务，再补受外部依赖变动影响的服务，重复引用只提示一次。 */
    @Test
    void requiredKeysFollowReferenceOrderBeforeExternalDependencyChanges() {
        externalDependencyEdited();
        Map<String, Object> job = svc("2", "CACHE", "${redis.url}", "BACKEND", "${backend.url}");
        Map<String, Object> web = svc("2", "CACHE", "${redis.url}");
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("1", "DB", "${ext.host}"), false), row("web", web, false),
                row("job", job, false), row("backend", svc("1"), false), row("redis", svc("1"), false)));
        List<String> selected = Arrays.asList(null, "job", " ", "web", "job", "@app");

        // 应用设置没有变化，预览同时列出勾选错误和依赖，正式提交先提示补选。
        AppReleasePreviewView preview = service.preview("app1", selected, Map.of(), "t1");
        assertThat(preview.selectedKeys()).containsExactly("job", "web", "@app");
        assertThat(preview.requiredKeys()).containsExactly("redis", "backend", "api");
        assertThat(preview.problems()).containsExactly("应用设置没有待发布的改动");
        assertThatThrownBy(() -> service.create("app1", selected, Map.of(), null, "bob", "t1"))
                .hasMessageContaining("需要一并勾选").hasMessageEndingWith("redis、backend、api");
        verify(client, never()).render(any());
        verify(releases, never()).insert(any());
    }

    /** 全部删除仍需走专门的下线流程。仅浏览待删除项时不应报错。 */
    @Test
    void removingTheLastServiceRequiresAnOfflineRelease() {
        live(2, Map.of("api", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), true)));
        AppReleasePreviewView pending = service.preview("app1", List.of(), Map.of(), "t1");
        assertThat(pending.problems()).isEmpty();
        assertThat(pending.pendingKeys()).containsExactly("api");

        AppReleasePreviewView deleting = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(deleting.problems()).containsExactly("发布后应用至少要保留一个服务");
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .hasMessage("发布后应用至少要保留一个服务");
        verify(client, never()).render(any());
        verify(releases, never()).insert(any());
    }

    /** 线上 web 引用 api。端口变化时即使 web 的草稿已移除引用，也要按线上配置重新渲染它。 */
    @ParameterizedTest
    @CsvSource({"8080, online, true", "9090, online, false", "8080, , false", "8080, '   ', false"})
    void retainedServicesMatchPreviewAndSnapshotWhenReferencedPortChanges(
            int port, String manifest, boolean keepWeb) {
        Map<String, Object> onlineWeb = svc("1", "BACKEND", "${api.url}");
        live(1, Map.of("api", svc("1"), "web", onlineWeb));
        releases.selectByNo("app1", 1).setManifest(manifest);
        Map<String, Object> api = svc("2");
        api.put("port", port);
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", api, false), row("web", svc("draft"), false)));

        // 重新渲染引用方不会要求用户勾选它，也不能把它尚未发布的草稿带入快照。
        AppReleasePreviewView preview = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.requiredKeys()).isEmpty();
        ArgumentCaptor<AppRenderRequestDTO> render = ArgumentCaptor.forClass(AppRenderRequestDTO.class);
        verify(client).render(render.capture());
        AppRenderRequestDTO request = render.getValue();
        Set<String> publishing = keepWeb ? Set.of("api") : Set.of("api", "web");
        assertThat(request.getSpec().getNodes()).extracting(AppNodeDTO::getKey)
                .containsExactlyInAnyOrderElementsOf(publishing);
        assertThat(request.getRetainedNodes()).isEqualTo(keepWeb ? Set.of("web") : null);
        assertThat(request.getPreviousManifest()).isEqualTo(keepWeb ? manifest : null);

        // 对照创建时落库的完整快照与预览时的实际渲染范围。
        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");
        AppSnapshot next = AppSnapshot.parse(createdSnapshot());
        assertThat(next.services().get("web")).isEqualTo(onlineWeb);
        assertThat(next.publishing().keySet()).isEqualTo(publishing);
        assertThat(next.retained()).isEqualTo(keepWeb ? Set.of("web") : Set.of());
    }

    /** 已删除服务的引用方必须重新校验，不能复用旧清单掩盖失效引用。 */
    @Test
    void removingReferencedServiceRevalidatesTheUnselectedCaller() {
        Map<String, Object> web = svc("1", "BACKEND", "${api.url}");
        live(1, Map.of("api", svc("1"), "web", web));
        releases.selectByNo("app1", 1).setManifest("online");
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("1"), true), row("web", web, false)));

        AppReleasePreviewView preview = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(preview.requiredKeys()).isEmpty();
        assertThat(preview.problems()).anySatisfy(message -> assertThat(message).contains("web", "不存在", "api"));
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .hasMessageContaining("web").hasMessageContaining("不存在的依赖或服务 api");
        verify(client, never()).render(any());
        verify(releases, never()).insert(any());
    }

    /** 发布预检沿用可解释的业务原因，解析及传输故障不回显异常原文。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void previewDistinguishesBusinessHintsFromTechnicalFailures(boolean business, CapturedOutput output) {
        live(1, Map.of("web", svc("v1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("web", svc("v2"), false)));
        RuntimeException failure = business ? new CloudPlatformException(1005, "工作负载规格有误")
                : new IllegalStateException("private-credentials");
        when(client.render(any())).thenThrow(failure);

        AppReleasePreviewView preview = service.preview("app1", List.of("web"), Map.of(), "t1");

        assertThat(preview.problems()).singleElement().satisfies(message -> {
            assertThat(message).contains("发布预检失败").doesNotContain("private-");
            if (business) {
                assertThat(message).contains("工作负载规格有误");
            }
        });
        assertThat(output.getAll()).doesNotContain("private-");
        verify(client).render(any());
        verify(releases, never()).insert(any());
    }

    @Test
    void adminInTenantViewCanPreviewAndPublishAHostPathImageChange() {
        Map<String, Object> server = svc("v1");
        server.put("volumes", List.of(Map.of("name", "movie-data", "type", "hostPath",
                "hostPath", Map.of("path", "/movie", "type", "Directory"))));
        live(106, Map.of("server", server));
        when(services.selectByApp("app1")).thenReturn(List.of(row("server", server, false)));
        // 手动发布新镜像需要按版本更新服务配置，模拟本次更新成功。
        when(services.updateWithVersion(any())).thenReturn(1);
        when(access.canManage()).thenReturn(true);
        List<String> selected = List.of("server");
        Map<String, String> tags = Map.of("server", "v2");
        // 预览和发布均需核对当前身份，更新镜像时须保留原挂载。
        assertThat(service.preview("app1", selected, tags, "t1").problems()).isEmpty();
        service.create("app1", selected, tags, null, "bob", "t1");
        AppSnapshot next = AppSnapshot.parse(createdSnapshot());
        assertThat(next.services().get("server")).containsEntry("imageTag", "v2")
                .containsEntry("volumes", server.get("volumes"));
    }

    @Test
    void releaseWebKeepsUnselectedHostPathServiceOutOfTheWriteSet() {
        Map<String, Object> server = svc("v1");
        server.put("volumes", List.of(Map.of("name", "movie-data", "type", "hostPath")));
        live(106, Map.of("web", svc("v1"), "server", server));
        releases.selectByNo("app1", 106).setManifest("online");
        when(services.selectByApp("app1")).thenReturn(List.of(row("web", svc("v2"), false), row("server", server, false)));
        AppReleasePreviewView preview = service.preview("app1", List.of("web"), Map.of(), "t1");
        assertThat(preview.problems()).isEmpty();
        ArgumentCaptor<AppRenderRequestDTO> request = ArgumentCaptor.forClass(AppRenderRequestDTO.class);
        verify(client).render(request.capture());
        assertThat(request.getValue().getRetainedNodes()).containsExactly("server");
        assertThat(request.getValue().getSpec().getNodes()).extracting(n -> n.getKey()).containsExactly("web");
        assertThat(request.getValue().isPreview()).isTrue();
        service.create("app1", List.of("web"), Map.of(), null, "bob", "t1");
        AppSnapshot next = AppSnapshot.parse(createdSnapshot());
        assertThat(next.services()).containsKeys("web", "server");
        assertThat(next.publishing()).containsOnlyKeys("web");
        assertThat(pipeline.problems(app, new AppSnapshot(next.services(), List.of())))
                .anyMatch(m -> m.contains("hostPath"));
    }

    @Test
    void releasingTheReferencingServiceAloneCarriesTheNewConnectionInfo() {
        externalDependencyEdited();
        AppReleasePreviewView v = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(v.requiredKeys()).isEmpty();

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");
        JsonNode snap = JSON.readTree(createdSnapshot());
        assertThat(snap.get("dependencies").get(0).get("external").get("host").asText()).isEqualTo("new.corp");
        assertThat(snap.get("services").get("job").get("imageTag").asText()).isEqualTo("1");   // 未勾选：仍是线上版本
    }

    @Test
    void createBlocksNewlyEnabledFeatureWhoseComponentIsMissing() {
        live(1, Map.of("api", svc("1")));
        Map<String, Object> hpa = svc("1");
        hpa.put("autoscalingEnabled", true);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", hpa, false)));

        AppReleasePreviewView v = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(v.problems()).anySatisfy(p -> assertThat(p).contains("api").contains("自动扩缩容"));
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("自动扩缩容");
        verify(releases, never()).insert(any());
    }

    @Test
    void liveFeatureWithMissingComponentOnlyWarns() {
        Map<String, Object> hpa = svc("1");
        hpa.put("autoscalingEnabled", true);
        live(1, Map.of("api", hpa, "job", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", hpa, false), row("job", svc("2"), false)));

        AppReleasePreviewView v = service.preview("app1", List.of("job"), Map.of(), "t1");
        assertThat(v.problems()).isEmpty();
        assertThat(v.warnings()).anySatisfy(w -> assertThat(w).contains("api").contains("自动扩缩容"));
    }

    @Test
    void copiedDraftBlocksOnlyTheServicesThatStillNeedTargetBindings() {
        Map<String, Object> api = svc("1");
        api.put("imagePullSecrets", List.of("test-registry"));
        AppCopyBindings.Prepared draft =
                copyBindings.prepare(new AppSnapshot(Map.of("api", api, "jobs", svc("1")), List.of()));
        PlatformAppCopy origin = new PlatformAppCopy();
        origin.setPendingJson(draft.pendingJson());
        when(copies.selectByTarget("app1")).thenReturn(origin);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", draft.services().get("api"), false),
                row("jobs", draft.services().get("jobs"), false)));

        assertThat(service.preview("app1", List.of("api"), Map.of(), "t1").problems())
                .anySatisfy(problem -> assertThat(problem).contains("api", "imagePullSecrets", "test-registry"));
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .hasMessageContaining("test-registry");
        verify(client, never()).render(any());
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());

        assertThat(service.preview("app1", List.of("jobs"), Map.of(), "t1").problems()).isEmpty();
        service.create("app1", List.of("jobs"), Map.of(), null, "bob", "t1");
        assertThat(AppSnapshot.parse(createdSnapshot()).services()).containsOnlyKeys("jobs");
        verify(executions).insert(any());
    }

    /** 复制来的服务还有待绑定项时，先报告绑定问题，不查询镜像归档。 */
    @Test
    void missingCopyBindingSuppressesPinnedImageLookup() {
        Map<String, Object> source = svc("main@sha256:" + "a".repeat(64));
        source.put("imagePullSecrets", List.of("source-registry"));
        // 使用复制流程生成真实的占位符和待绑定信息，避免测试自行约定其存储格式。
        AppCopyBindings.Prepared copy = copyBindings.prepare(new AppSnapshot(Map.of("api", source), List.of()));
        PlatformAppCopy origin = new PlatformAppCopy();
        origin.setPendingJson(copy.pendingJson());
        when(copies.selectByTarget("app1")).thenReturn(origin);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", copy.services().get("api"), false)));

        AppReleasePreviewView preview = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(preview.changes().getFirst().toImage()).contains("@sha256:");
        assertThat(preview.problems()).anySatisfy(message -> assertThat(message).contains("source-registry"));
        Mockito.verifyNoInteractions(artifactLookup);
    }

    @Test
    void unchangedDesiredIsNotPending() {
        live(1, Map.of("api", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        AppReleasePreviewView v = service.preview("app1", List.of(), Map.of(), "t1");
        assertThat(v.pendingKeys()).isEmpty();
    }

    @Test
    void changedAndNewServicesArePending() {
        live(1, Map.of("api", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("2"), false), row("job", svc("1"), false)));
        AppReleasePreviewView v = service.preview("app1", List.of(), Map.of(), "t1");
        assertThat(v.pendingKeys()).containsExactlyInAnyOrder("api", "job");
        assertThat(v.changes()).anySatisfy(c -> {
            assertThat(c.key()).isEqualTo("api");
            assertThat(c.type()).isEqualTo("CHANGED");
            assertThat(c.fields()).contains("imageTag");
        });
    }

    @Test
    void snapshotIsLivePlusSelectedMinusDeletedAndRestStayPending() {
        live(3, Map.of("api", svc("1"), "old", svc("1"), "keep", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("2"), false),
                row("old", svc("1"), true),
                row("keep", svc("9"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(3);

        service.create("app1", List.of("api", "old"), Map.of(), "note", "bob", "t1");

        String snap = createdSnapshot();
        JsonNode services = JSON.readTree(snap).get("services");
        assertThat(services.has("old")).isFalse();
        assertThat(services.get("api").get("imageTag").asText()).isEqualTo("2");
        assertThat(services.get("keep").get("imageTag").asText()).isEqualTo("1");   // 未勾选：仍是线上版本
    }

    @Test
    void editingDesiredAfterCreateDoesNotChangeSnapshot() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(null);
        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");
        ArgumentCaptor<PlatformAppRelease> cap = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(cap.capture());
        PlatformAppRelease release = cap.getValue();
        release.setReleaseNo(1);

        // 发布中用户又改了 desired（标签 2、端口、变量都变）：执行器渲染用的是快照，不是 desired
        Map<String, Object> edited = svc("2", "MODE", "debug");
        edited.put("port", 9999);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", edited, false)));

        AppRenderRequestDTO req = pipeline.build(app, release);
        AppNodeDTO node = req.getSpec().getNodes().get(0);
        assertThat(node.getParams()).containsEntry("image", "harbor.local/demo/x:1");
        assertThat(node.getParams()).containsEntry("port", 8080);
        assertThat(req.getInjectByNode().get("api")).noneMatch(i -> "MODE".equals(i.getName())
                && "debug".equals(i.getValue()));
    }

    @Test
    void selectingServiceThatReferencesUnreleasedServiceListsKeysToAdd() {
        Map<String, Object> web = svc("1", "BACKEND", "${api.url}");
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("web", web, false), row("api", svc("1"), false)));
        AppReleasePreviewView v = service.preview("app1", List.of("web"), Map.of(), "t1");
        assertThat(v.requiredKeys()).containsExactly("api");

        assertThatThrownBy(() -> service.create("app1", List.of("web"), Map.of(), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("api");
        verify(releases, never()).insert(any());
    }

    @Test
    void unresolvableReferenceBlocksRelease() {
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("web", svc("1", "DB", "${nope.host}"), false)));
        assertThatThrownBy(() -> service.create("app1", List.of("web"), Map.of(), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("nope");
    }

    @Test
    void precheckFailsWhenReferencedMiddlewareNotReadyAndNamesDependency() {
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setAppId("app1");
        dep.setDepKey("order-db");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("mw1");
        when(depRows.selectByApp("app1")).thenReturn(List.of(dep));
        when(middleware.statusOf("mw1")).thenReturn("CREATING");
        ConnInfo info = ConnInfo.of("mysql", "db.demo.svc", 3306).build();
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setInfo(info);
        when(middleware.connection("mw1", "t1")).thenReturn(dto);

        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("1", "DB", "${order-db.host}"), false)));
        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");

        ArgumentCaptor<PlatformAppRelease> cap = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(cap.capture());
        PlatformAppRelease release = cap.getValue();
        release.setReleaseNo(1);
        when(releases.selectByNo("app1", 1)).thenReturn(release);
        PlatformAppExecution exec = new PlatformAppExecution();
        exec.setAppId("app1");
        exec.setReleaseNo(1);

        assertThatThrownBy(() -> pipeline.check(exec))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("order-db");
    }

    @Test
    void degradedMiddlewarePassesPrecheckAndWarnsInPreview() {
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setAppId("app1");
        dep.setDepKey("es");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("mw1");
        when(depRows.selectByApp("app1")).thenReturn(List.of(dep));
        when(middleware.statusOf("mw1")).thenReturn("DEGRADED");
        ConnInfo info = ConnInfo.of("elasticsearch", "es.demo.svc", 9200).build();
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setInfo(info);
        when(middleware.connection("mw1", "t1")).thenReturn(dto);
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("1", "ES", "${es.host}"), false)));

        AppReleasePreviewView v = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(v.warnings()).anyMatch(w -> w.contains("es") && w.contains("降级"));

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");
        ArgumentCaptor<PlatformAppRelease> cap = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(cap.capture());
        PlatformAppRelease release = cap.getValue();
        release.setReleaseNo(1);
        when(releases.selectByNo("app1", 1)).thenReturn(release);
        PlatformAppExecution exec = new PlatformAppExecution();
        exec.setAppId("app1");
        exec.setReleaseNo(1);

        pipeline.check(exec);   // 降级不挡
    }

    @Test
    void activePendingOrRunningExecutionRejectsNewRelease() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        for (String status : List.of("PENDING", "RUNNING")) {
            PlatformAppExecution active = new PlatformAppExecution();
            active.setId(5L);
            active.setStatus(status);
            when(executions.selectActiveByApp("app1")).thenReturn(active);
            assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                    .isInstanceOf(CloudPlatformException.class);
        }
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());
    }

    @Test
    void interruptedExecutionIsSupersededAndReleaseProceeds() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        PlatformAppExecution old = new PlatformAppExecution();
        old.setId(5L);
        old.setStatus("INTERRUPTED");
        old.setReleaseNo(1);
        when(executions.selectActiveByApp("app1")).thenReturn(old);
        when(releases.selectMaxNo("app1")).thenReturn(1);
        when(executions.supersedeInterrupted(ArgumentMatchers.eq(5L),
                ArgumentMatchers.eq("被新发布取代"), any())).thenReturn(1);

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");

        verify(executions).supersedeInterrupted(ArgumentMatchers.eq(5L),
                ArgumentMatchers.eq("被新发布取代"), any());
        verify(executions).insert(any());
    }

    @Test
    void supersedeLosingTheRaceRejectsAndWritesNothing() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        PlatformAppExecution old = new PlatformAppExecution();
        old.setId(5L);
        old.setStatus("INTERRUPTED");
        when(executions.selectActiveByApp("app1")).thenReturn(old);
        when(executions.supersedeInterrupted(any(), any(), any())).thenReturn(0);   // 用户刚好点了继续

        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class);
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());
    }

    @Test
    void unreferencedNotReadyDependencyDoesNotBlockRelease() {
        PlatformAppDependency cache = new PlatformAppDependency();
        cache.setAppId("app1");
        cache.setDepKey("cache");
        cache.setType("MIDDLEWARE");
        cache.setInstanceId("mw9");
        when(depRows.selectByApp("app1")).thenReturn(List.of(cache));
        when(middleware.statusOf("mw9")).thenReturn("CREATING");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1", "MODE", "info"), false)));

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");   // 不应因 cache 抛错
        ArgumentCaptor<PlatformAppRelease> cap = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(cap.capture());
        PlatformAppRelease release = cap.getValue();
        release.setReleaseNo(1);
        when(releases.selectByNo("app1", 1)).thenReturn(release);
        PlatformAppExecution exec = new PlatformAppExecution();
        exec.setAppId("app1");
        exec.setReleaseNo(1);

        pipeline.check(exec);   // 不抛
        verify(middleware, never()).connection(any(), any());
        verify(middleware, never()).statusOf("mw9");
    }

    @Test
    void liveOnlyServiceWithoutRowIsPendingDeleteAndListedInOverview() {
        live(1, Map.of("api", svc("1"), "ghost", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));

        AppReleasePreviewView v = service.preview("app1", List.of("ghost"), Map.of(), "t1");
        assertThat(v.pendingKeys()).containsExactly("ghost");
        assertThat(v.changes().get(0).type()).isEqualTo("DELETED");
        assertThat(v.problems()).isEmpty();

        AppOverviewView overview = service.overview("app1", "t1");
        assertThat(overview.services()).anySatisfy(s -> {
            assertThat(s.key()).isEqualTo("ghost");
            assertThat(s.pending()).isEqualTo("DELETED");
            assertThat(s.version()).isNull();
            assertThat(s.desired()).isNotNull();
        });

        service.create("app1", List.of("ghost"), Map.of(), null, "bob", "t1");
        assertThat(JSON.readTree(createdSnapshot()).get("services").has("ghost")).isFalse();
    }

    @Test
    void overviewCarriesDesiredAndVersionAndNotReleased() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        AppOverviewView overview = service.overview("app1", "t1");
        AppOverviewView.ServiceRow s = overview.services().get(0);
        assertThat(s.state()).isEqualTo("NOT_RELEASED");
        assertThat(s.version()).isEqualTo(1);
        assertThat(s.desired()).containsEntry("imageTag", "1");
        assertThat(s.podIssues()).isEmpty();
    }

    /** 未就绪时把 Pod 级归因带到服务行（前端拿它做「为什么」并跳到事件页签）。 */
    @Test
    void overviewCarriesPodIssuesForUnreadyWorkload() {
        app.setLiveReleaseNo(1);
        PlatformAppRelease r = new PlatformAppRelease();
        r.setReleaseNo(1);
        r.setSnapshotJson(JSON.writeValueAsString(Map.of("services", Map.of("api", svc("1")), "dependencies", List.of())));
        AppObjectRefDTO ref = new AppObjectRefDTO();
        ref.setKind("Deployment");
        ref.setNamespace("demo");
        ref.setName("shop-api");
        r.setObjectsJson(JSON.writeValueAsString(List.of(ref)));
        when(releases.selectByNo("app1", 1)).thenReturn(r);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));

        AppObjectStatusDTO st = new AppObjectStatusDTO();
        st.setKind("Deployment");
        st.setName("shop-api");
        st.setState("FAILED");
        st.setPodIssues(List.of("Pod shop-api-abc：容器 web 拉取镜像失败（ImagePullBackOff）：not found"));
        AppStatusResultDTO result = new AppStatusResultDTO();
        result.setObjects(List.of(st));
        when(client.status(any())).thenReturn(result);

        AppOverviewView.ServiceRow s = service.overview("app1", "t1").services().get(0);

        assertThat(s.state()).isEqualTo("FAILED");
        assertThat(s.podIssues())
                .containsExactly("Pod shop-api-abc：容器 web 拉取镜像失败（ImagePullBackOff）：not found");
    }

    @Test
    void overviewShowsOnlyReleasedHttpsAddressAndPath() {
        Map<String, Object> d = svc("1");
        d.put("expose", "gateway-https");
        d.put("gatewayPathPrefix", "/published");
        PlatformIngressPort held = new PlatformIngressPort();
        held.setServiceKey("api");
        held.setPort(20003);
        held.setProtocol(IngressPortService.HTTPS_RESERVED);
        when(ingressPorts.activeOfApp("app1")).thenReturn(List.of(held));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", d, false)));
        AppOverviewView.Ingress reserved = service.overview("app1", "t1").services().get(0).ingress();
        assertThat(reserved.protocol()).isEqualTo("HTTPS");
        assertThat(reserved.reason()).isEqualTo("PendingRelease");
        assertThat(reserved.hostname()).isNull();
        live(1, Map.of("api", d));
        held.setProtocol("HTTPS");
        d.put("gatewayPathPrefix", "/draft");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", d, false)));
        AppOverviewView.Ingress ingress = service.overview("app1", "t1").services().get(0).ingress();
        assertThat(ingress.hostname()).isNull();
        assertThat(ingress.pathPrefix()).isEqualTo("/published");
        IngressListenerSetStatusDTO status = new IngressListenerSetStatusDTO();
        IngressListenerSetStatusDTO.Listener listener = new IngressListenerSetStatusDTO.Listener();
        listener.setName("p20003-https");
        listener.setProtocol("HTTPS");
        listener.setPort(20003);
        listener.setTlsSecret("my-tls");
        listener.setHostname("custom.example.org");
        listener.setProgrammed(true);
        status.setListeners(List.of(listener));
        when(client.ingressListenerSetStatus(any(), any(), eq("platform-ingress"))).thenReturn(status);
        assertThat(service.overview("app1", "t1").services().get(0).ingress().programmed()).isTrue();
        assertThat(service.overview("app1", "t1").services().get(0).ingress().hostname()).isEqualTo("custom.example.org");
        listener.setTlsSecret(null);
        AppOverviewView.Ingress drift = service.overview("app1", "t1").services().get(0).ingress();
        assertThat(drift.programmed()).isFalse();
        assertThat(drift.reason()).isEqualTo("ListenerMismatch");
        listener.setProgrammed(false);
        assertThat(service.overview("app1", "t1").services().get(0).ingress().hostname()).isNull();
    }

    @Test
    void overviewShowsIngressStatus() {
        Map<String, Object> d = svc("1");
        d.put("expose", "gateway-tcp");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", d, false), row("web", svc("1"), false)));
        PlatformIngressPort held = new PlatformIngressPort();
        held.setAppId("app1");
        held.setServiceKey("api");
        held.setPort(20003);
        held.setProtocol("TCP");
        when(ingressPorts.activeOfApp("app1")).thenReturn(List.of(held));
        IngressListenerSetStatusDTO st =
                new IngressListenerSetStatusDTO();
        st.setExists(true);
        IngressListenerSetStatusDTO.Listener l =
                new IngressListenerSetStatusDTO.Listener();
        l.setName("p20003");
        l.setPort(20003);
        l.setProgrammed(true);
        st.setListeners(List.of(l));
        when(client.ingressListenerSetStatus(any(), any(), eq("platform-ingress"))).thenReturn(st);

        List<AppOverviewView.ServiceRow> rows = service.overview("app1", "t1").services();

        AppOverviewView.ServiceRow api = rows.stream().filter(r -> r.key().equals("api")).findFirst().orElseThrow();
        assertThat(api.ingress().port()).isEqualTo(20003);
        assertThat(api.ingress().protocol()).isEqualTo("TCP");
        assertThat(api.ingress().programmed()).isTrue();
        assertThat(api.ingress().conflicted()).isFalse();
        assertThat(rows.stream().filter(r -> r.key().equals("web")).findFirst().orElseThrow().ingress()).isNull();
    }

    @Test
    void overviewCarriesTheLiveNodePortOfEachService() {
        // 自动分配的 NodePort 只有集群知道：概览按线上 Service 现读，挂到对应服务行上
        live(1, Map.of("api", svc("1"), "worker", svc("1")));
        PlatformAppRelease r = releases.selectByNo("app1", 1);
        r.setObjectsJson("[{\"kind\":\"Service\",\"namespace\":\"ns\",\"name\":\"shop-api\"},"
                + "{\"kind\":\"Deployment\",\"namespace\":\"ns\",\"name\":\"shop-api\"}]");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false), row("worker", svc("1"), false)));
        AppObjectStatusDTO svcStatus = new AppObjectStatusDTO();
        svcStatus.setKind("Service");
        svcStatus.setName("shop-api");
        svcStatus.setState("READY");
        svcStatus.setNodePort(31234);
        AppObjectStatusDTO dep = new AppObjectStatusDTO();
        dep.setKind("Deployment");
        dep.setName("shop-api");
        dep.setState("READY");
        AppStatusResultDTO result = new AppStatusResultDTO();
        result.setObjects(List.of(svcStatus, dep));
        when(client.status(any())).thenReturn(result);

        List<AppOverviewView.ServiceRow> rows = service.overview("app1", "t1").services();

        AppOverviewView.ServiceRow api = rows.stream().filter(x -> x.key().equals("api")).findFirst().orElseThrow();
        assertThat(api.nodePort()).isEqualTo(31234);
        assertThat(api.state()).isEqualTo("READY");
        assertThat(rows.stream().filter(x -> x.key().equals("worker")).findFirst().orElseThrow().nodePort()).isNull();
    }

    @Test
    void overviewIngressStatusUnknownWhenTheClusterCannotBeRead() {
        Map<String, Object> d = svc("1");
        d.put("expose", "gateway-http");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", d, false)));
        PlatformIngressPort held = new PlatformIngressPort();
        held.setServiceKey("api");
        held.setPort(20001);
        held.setProtocol("HTTP");
        when(ingressPorts.activeOfApp("app1")).thenReturn(List.of(held));
        when(client.ingressListenerSetStatus(any(), any(), any())).thenThrow(new RuntimeException("down"));

        AppOverviewView.ServiceRow api = service.overview("app1", "t1").services().get(0);

        assertThat(api.ingress().port()).isEqualTo(20001);
        assertThat(api.ingress().programmed()).isNull();   // 前端显示「状态未知」
    }

    @Test
    void liveReleaseChangedInsideTransactionIsRejected() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        PlatformApplication moved = new PlatformApplication();
        moved.setId("app1");
        moved.setTenantId("t1");
        moved.setLiveReleaseNo(7);
        when(apps.selectByIdForUpdate("app1")).thenReturn(moved);   // 事务内锁定的版本已推进

        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("线上已变化");
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());
    }

    @Test
    void imageOverrideWorksWhenDesiredEqualsLive() {
        live(1, Map.of("api", svc("1.4.2")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1.4.2"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);

        AppReleasePreviewView v = service.preview("app1", List.of("api"), Map.of("api", "1.4.3"), "t1");
        assertThat(v.problems()).isEmpty();
        assertThat(v.changes()).singleElement().satisfies(c -> {
            assertThat(c.type()).isEqualTo("CHANGED");
            assertThat(c.fields()).contains("imageTag");
            assertThat(c.fromImage()).endsWith(":1.4.2");
            assertThat(c.toImage()).endsWith(":1.4.3");
        });
        verify(services, never()).updateWithVersion(any());   // 预览不落库

        service.create("app1", List.of("api"), Map.of("api", "1.4.3"), null, "bob", "t1");
        ArgumentCaptor<PlatformAppService> cap = ArgumentCaptor.forClass(PlatformAppService.class);
        verify(services).updateWithVersion(cap.capture());
        assertThat(cap.getValue().getDesiredJson()).contains("\"imageTag\":\"1.4.3\"");
        assertThat(cap.getValue().getVersion()).isEqualTo(1);
        assertThat(createdSnapshot()).contains("\"imageTag\":\"1.4.3\"");
    }

    @Test
    void imageOverrideLosingOptimisticLockIsConflictAndNoRelease() {
        live(1, Map.of("api", svc("1.4.2")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1.4.2"), false)));
        when(services.updateWithVersion(any())).thenReturn(0);

        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of("api", "1.4.3"), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("冲突");
        verify(releases, never()).insert(any());
    }

    /** 空勾选的预览仍展示镜像问题，提交则优先提示用户选择改动。 */
    @Test
    void imageOverrideForUnselectedServiceIsAnError() {
        live(1, Map.of("api", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        AppReleasePreviewView preview = service.preview("app1", List.of(), Map.of("api", "2"), "t1");
        assertThat(preview.problems()).containsExactly("镜像 tag 只能用于本次勾选的、非删除的服务：api");
        assertThatThrownBy(() -> service.create("app1", List.of(), Map.of("api", "2"), null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessage("请至少勾选一项改动");
        verify(services, never()).updateWithVersion(any());
        verify(releases, never()).insert(any());
    }

    /** 勾选已有改动的 api，保证提交能走到镜像目标校验，分别覆盖未勾选、待删除和不存在的服务。 */
    @ParameterizedTest
    @ValueSource(strings = {"web", "old", "missing"})
    void invalidImageTargetBlocksAnOtherwiseSelectedRelease(String target) {
        live(1, Map.of("api", svc("1"), "web", svc("1"), "old", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("2"), false), row("web", svc("1"), false), row("old", svc("1"), true)));
        List<String> selected = "web".equals(target) ? List.of("api") : List.of("api", target);
        Map<String, String> images = Map.of(target, "3");
        String problem = "镜像 tag 只能用于本次勾选的、非删除的服务：" + target;

        // 缺失服务还会触发勾选校验，预览与提交都应保留镜像错误在前的顺序。
        AppReleasePreviewView preview = service.preview("app1", selected, images, "t1");
        List<String> expected = "missing".equals(target)
                ? List.of(problem, "服务 missing 没有待发布的改动") : List.of(problem);
        assertThat(preview.problems()).containsExactlyElementsOf(expected);
        assertThatThrownBy(() -> service.create("app1", selected, images, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessage(String.join("；", expected));
        verify(client, never()).render(any());
        verify(services, never()).updateWithVersion(any());
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());
    }

    /** 标签覆盖后与已保存草稿相同，仍可发布草稿，但不能多写一次版本。 */
    @Test
    void matchingTrimmedTagPublishesDraftWithoutWritingAnotherVersion() {
        live(1, Map.of("api", svc("1")));
        PlatformAppService draft = row("api", AppServiceDesired.normalize(svc("2")), false);
        when(services.selectByApp("app1")).thenReturn(List.of(draft));
        // 即便更新可以成功，也不应发起这次无变化的写入。
        when(services.updateWithVersion(any())).thenReturn(1);
        Map<String, String> images = Map.of("api", " 2 ");

        // 预览和正式发布都采用去空白的标签，版本更新只取决于与草稿的差异。
        AppReleasePreviewView preview = service.preview("app1", List.of("api"), images, "t1");
        assertThat(preview.changes()).singleElement().satisfies(change ->
                assertThat(change.toImage()).isEqualTo("harbor.local/demo/x:2"));
        service.create("app1", List.of("api"), images, null, "bob", "t1");
        AppSnapshot next = AppSnapshot.parse(createdSnapshot());
        assertThat(next.services().get("api")).containsEntry("imageTag", "2");
        verify(services, never()).updateWithVersion(any());
    }

    /** 同一服务的手工标签与构建产物互斥，冲突时在依赖计算及任何写入前拒绝。 */
    @Test
    void explicitArtifactCannotReplaceAManualTagForTheSameService() {
        Batch batch = fiveServices();
        BuildArtifact target = batch.targets().getFirst();
        List<String> selected = List.of(target.serviceKey());
        Map<String, String> tags = Map.of(target.serviceKey(), "manual");

        assertThatThrownBy(() -> service.preview("app1", selected, tags, "t1", target))
                .hasMessage("同一服务只能选择构建产物或手工镜像标签");
        assertThatThrownBy(() -> service.create("app1", selected, tags, null, "bob", "t1", target))
                .hasMessage("同一服务只能选择构建产物或手工镜像标签");
        verify(depRows, never()).selectByApp(any());
        verify(services, never()).updateWithVersion(any());
        verify(releases, never()).insert(any());
        Mockito.verifyNoInteractions(artifactLookup);
    }

    @Test
    void credentialsAreForgottenWhenTransactionBodyFails() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        Mockito.doAnswer(inv -> {
            ((PlatformAppExecution) inv.getArgument(0)).setId(55L);
            return 1;
        }).when(executions).insert(any());
        Mockito.doThrow(new IllegalStateException("db down")).when(apps).updateById(any());

        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(credentials.getExecution(55L)).isNull();
    }

    @Test
    void credentialLikeLiteralWarnsInPreviewButNeverBlocks() {
        Map<String, Object> d = svc("1", "DB_PASSWORD", "hunter2", "TOKEN_TTL", "3600");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", d, false)));

        AppReleasePreviewView v = service.preview("app1", List.of("api"), Map.of(), "t1");
        assertThat(v.warnings()).hasSize(1);
        assertThat(v.warnings().get(0)).contains("DB_PASSWORD");
        assertThat(v.problems()).isEmpty();

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");   // 不阻断
        verify(releases).insert(any());
    }

    @Test
    void createWritesReleaseAndExecutionRemembersCredentialAndSetsDeploying() {
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(4);
        Mockito.doAnswer(inv -> {
            ((PlatformAppExecution) inv.getArgument(0)).setId(88L);
            return 1;
        }).when(executions).insert(any());

        Long id = service.create("app1", List.of("api"), Map.of(), "n", "bob", "t1");

        assertThat(id).isEqualTo(88L);
        ArgumentCaptor<PlatformAppExecution> cap = ArgumentCaptor.forClass(PlatformAppExecution.class);
        verify(executions).insert(cap.capture());
        assertThat(cap.getValue().getReleaseNo()).isEqualTo(5);
        assertThat(cap.getValue().getStatus()).isEqualTo("PENDING");
        assertThat(credentials.getExecution(88L)).isEqualTo("Bearer tok");
        ArgumentCaptor<PlatformApplication> st = ArgumentCaptor.forClass(PlatformApplication.class);
        verify(apps).updateById(st.capture());
        assertThat(st.getValue().getStatus()).isEqualTo("DEPLOYING");
    }

    @Test
    void otherTenantCannotAccess() {
        assertThatThrownBy(() -> service.preview("app1", List.of(), Map.of(), "t2"))
                .isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t2"))
                .isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> service.overview("app1", "t2")).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> service.activeExecution("app1", "t2")).isInstanceOf(CloudPlatformException.class);
        verify(releases, never()).insert(any());
    }

    @Test
    void resumeChecksTenantBeforeCallingExecutor() {
        PlatformAppExecution exec = new PlatformAppExecution();
        exec.setId(9L);
        exec.setAppId("app1");
        when(executions.selectById(9L)).thenReturn(exec);
        assertThatThrownBy(() -> service.resume(9L, "bob", "t2")).isInstanceOf(CloudPlatformException.class);
        verify(executor, never()).resume(any(), any());

        service.resume(9L, "bob", "t1");
        verify(executor).resume(9L, "bob");
    }

    @Test
    void snapshotNeverContainsPasswordValues() {
        PlatformAppDependency ext = new PlatformAppDependency();
        ext.setAppId("app1");
        ext.setDepKey("ext");
        ext.setType("EXTERNAL");
        ext.setExternalJson("{\"protocol\":\"mysql\",\"host\":\"h\",\"port\":3306,\"secretName\":\"s\","
                + "\"usernameKey\":\"u\",\"passwordKey\":\"p\",\"password\":\"hunter2\"}");
        when(depRows.selectByApp("app1")).thenReturn(List.of(ext));
        Map<String, Object> d = svc("1", "A", "b");
        d.put("env", List.of(Map.of("name", "DB_PASSWORD", "kind", "SECRET", "secretName", "s", "secretKey", "p")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", d, false)));

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");
        String snap = createdSnapshot();
        assertThat(snap).doesNotContain("hunter2");
        assertThat(snap).contains("\"secretName\":\"s\"");
    }

    @Test
    void renderRequestResolvesReferencesAtRenderTime() {
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setAppId("app1");
        dep.setDepKey("cache");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("mw2");
        when(depRows.selectByApp("app1")).thenReturn(List.of(dep));
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setInfo(ConnInfo.of("redis", "redis.demo.svc", 6379).build());
        when(middleware.connection("mw2", "t1")).thenReturn(dto);
        Map<String, Object> d = svc("1", "REDIS", "${cache.address}");
        d.remove("port");
        when(services.selectByApp("app1")).thenReturn(List.of(row("worker", d, false)));
        service.create("app1", List.of("worker"), Map.of(), null, "bob", "t1");

        ArgumentCaptor<PlatformAppRelease> cap = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(cap.capture());
        assertThat(cap.getValue().getSnapshotJson()).contains("${cache.address}");   // 快照存未解析的引用

        AppRenderRequestDTO req = pipeline.build(app, cap.getValue());
        assertThat(req.getSpec().getNodes()).hasSize(1);
        assertThat(req.getSpec().getNodes().get(0).getKind()).isEqualTo("WORKER");
        assertThat(req.getSpec().getNodes().get(0).getParams()).containsEntry("image", "harbor.local/demo/x:1");
        assertThat(req.getInjectByNode().get("worker")).anySatisfy(i -> {
            assertThat(i.getName()).isEqualTo("REDIS");
            assertThat(i.getValue()).isEqualTo("redis.demo.svc:6379");
        });
    }

    // ---------- 回滚 ----------

    private PlatformAppRelease history(int no, String status, Map<String, Map<String, Object>> svcs,
                                       List<PlatformAppDependency> deps) {
        PlatformAppRelease r = new PlatformAppRelease();
        r.setId((long) no);
        r.setAppId("app1");
        r.setReleaseNo(no);
        r.setStatus(status);
        r.setSnapshotJson(new AppSnapshot(new TreeMap<>(svcs), deps).toJson());
        when(releases.selectByNo("app1", no)).thenReturn(r);
        return r;
    }

    private PlatformAppDependency mwDep(String key, String instanceId) {
        PlatformAppDependency d = new PlatformAppDependency();
        d.setAppId("app1");
        d.setDepKey(key);
        d.setType("MIDDLEWARE");
        d.setInstanceId(instanceId);
        return d;
    }

    private PlatformAppRelease inserted() {
        ArgumentCaptor<PlatformAppRelease> cap = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(cap.capture());
        return cap.getValue();
    }

    @Test
    void tenantReleaseAndRollbackRejectSnapshotsWithWildcardTolerations() {
        Map<String, Object> restricted = svc("1");
        restricted.put("tolerations", List.of(Map.of("operator", "Exists")));
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", restricted), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", restricted, false)));
        when(releases.selectMaxNo("app1")).thenReturn(3);
        assertThat(service.preview("app1", List.of("api"), Map.of(), "t1").problems())
                .anyMatch(message -> message.contains("控制面"));
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .hasMessageContaining("控制面");
        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .hasMessageContaining("控制面");
        verify(releases, never()).insert(any());
        verify(services, never()).updateWithVersion(any());
    }

    /** 回滚来源中凭据引用缺键，必须在同步草稿和写入发布记录之前拒绝。 */
    @Test
    void rollbackRejectsIncompleteSecretBeforeAnyReleaseWrite() {
        Map<String, Object> invalid = svc("1");
        invalid.put("env", List.of(Map.of("name", "DB_PASSWORD", "kind", "SECRET", "secretName", "db")));
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", invalid), List.of());
        when(releases.selectMaxNo("app1")).thenReturn(3);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .hasMessageContaining("无法回滚到发布 1").hasMessageContaining("api")
                .hasMessageContaining("DB_PASSWORD").hasMessageContaining("Secret");
        verify(services, never()).updateWithVersion(any());
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());
    }

    @Test
    void rollbackCreatesRollbackReleaseFromSourceSnapshot() {
        live(3, Map.of("api", svc("2")));
        PlatformAppRelease source = history(1, "DEPLOYED", Map.of("api", svc("1")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);
        when(releases.selectMaxNo("app1")).thenReturn(3);
        Mockito.doAnswer(inv -> {
            ((PlatformAppExecution) inv.getArgument(0)).setId(77L);
            return 1;
        }).when(executions).insert(any());

        Long id = service.rollback("app1", 1, "回退", "bob", "t1");

        assertThat(id).isEqualTo(77L);
        PlatformAppRelease r = inserted();
        assertThat(r.getType()).isEqualTo("ROLLBACK");
        assertThat(r.getSourceReleaseNo()).isEqualTo(1);
        assertThat(r.getReleaseNo()).isEqualTo(4);
        assertThat(r.getSnapshotJson()).isEqualTo(source.getSnapshotJson());
        assertThat(r.getNote()).isEqualTo("回退");
        ArgumentCaptor<PlatformAppExecution> ex = ArgumentCaptor.forClass(PlatformAppExecution.class);
        verify(executions).insert(ex.capture());
        assertThat(ex.getValue().getReleaseNo()).isEqualTo(4);
        assertThat(credentials.getExecution(77L)).isEqualTo("Bearer tok");
        ArgumentCaptor<PlatformApplication> st = ArgumentCaptor.forClass(PlatformApplication.class);
        verify(apps).updateById(st.capture());
        assertThat(st.getValue().getStatus()).isEqualTo("DEPLOYING");
    }

    @Test
    void previewReportsPortConflictAndSubmittingPreservesTheBusinessCode() {
        Map<String, Object> desired = svc("2");
        desired.put("expose", "nodeport");
        desired.put("nodePort", 32397);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", desired, false)));
        Mockito.doThrow(new CloudPlatformException(10054, "端口已预留"))
                .when(nodePorts).checkRelease(eq(app), any());

        assertThat(service.preview("app1", List.of("api"), Map.of(), "t1").problems()).contains("端口已预留");
        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .isInstanceOfSatisfying(CloudPlatformException.class, ex -> assertThat(ex.getCode()).isEqualTo(10054))
                .hasMessage("端口已预留");
        verify(executions, never()).insert(any());
        verify(releases, never()).insert(any());
    }

    @Test
    void rollbackKeepsConflictCodeAndSourceReleaseWithoutChangingTheLiveVersion() {
        Map<String, Object> historical = svc("1");
        historical.put("expose", "nodeport");
        historical.put("nodePort", 32397);
        history(1, "DEPLOYED", Map.of("api", historical), List.of());
        live(2, Map.of("api", svc("2")));
        Mockito.doThrow(new CloudPlatformException(10054, "端口已预留"))
                .when(nodePorts).checkRelease(eq(app), any());

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOfSatisfying(CloudPlatformException.class, ex -> assertThat(ex.getCode()).isEqualTo(10054))
                .hasMessage("无法回滚到发布 1：端口已预留");
        assertThat(app.getLiveReleaseNo()).isEqualTo(2);
        verify(services, never()).updateWithVersion(any());
        verify(executions, never()).insert(any());
        verify(releases, never()).insert(any());
    }

    @Test
    void twoServicesWithTheSameFixedNodePortAreReported() {
        Map<String, Object> a = new LinkedHashMap<>(svc("1"));
        a.put("expose", "nodeport");
        a.put("nodePort", 30080);
        Map<String, Object> b = new LinkedHashMap<>(a);
        Map<String, Object> c = new LinkedHashMap<>(svc("1"));
        c.put("expose", "nodeport");   // 自动分配不算冲突
        AppSnapshot snap = new AppSnapshot(new TreeMap<>(Map.of("api", a, "web", b, "x", c)), List.of());

        assertThat(pipeline.problems(app, snap))
                .containsExactly("web：NodePort 端口 30080 已被服务 api 使用");
        assertThatThrownBy(() -> pipeline.validate(app, snap))
                .isInstanceOfSatisfying(CloudPlatformException.class, ex -> assertThat(ex.getCode()).isEqualTo(10054));
    }

    // ------------------------------------------------------------------ 下线

    @Test
    void offlineCreatesAnOfflineReleaseWithNoServicesAndKeepsDesired() {
        live(3, Map.of("api", svc("2")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(3);
        Mockito.doAnswer(inv -> {
            ((PlatformAppExecution) inv.getArgument(0)).setId(78L);
            return 1;
        }).when(executions).insert(any());

        Long id = service.offline("app1", "维护", "bob", "t1");

        assertThat(id).isEqualTo(78L);
        PlatformAppRelease r = inserted();
        assertThat(r.getType()).isEqualTo("OFFLINE");
        assertThat(r.getReleaseNo()).isEqualTo(4);
        assertThat(AppSnapshot.parse(r.getSnapshotJson()).services()).isEmpty();
        assertThat(r.getNote()).isEqualTo("维护");
        assertThat(credentials.getExecution(78L)).isEqualTo("Bearer tok");
        verify(services, never()).updateWithVersion(any());   // 服务配置不动
        verify(services, never()).insert(any());
    }

    @Test
    void offlineRefusesWhenNeverReleased() {
        assertThatThrownBy(() -> service.offline("app1", null, "bob", "t1"))
                .hasMessageContaining("尚未上线");
        verify(releases, never()).insert(any());
    }

    @Test
    void offlineRefusesWhenAlreadyOffline() {
        live(4, Map.of());

        assertThatThrownBy(() -> service.offline("app1", null, "bob", "t1"))
                .hasMessageContaining("已下线");
        verify(releases, never()).insert(any());
    }

    @Test
    void offlineRefusesWhileAReleaseIsRunning() {
        live(3, Map.of("api", svc("2")));
        PlatformAppExecution running = new PlatformAppExecution();
        running.setStatus("RUNNING");
        when(executions.selectActiveByApp("app1")).thenReturn(running);

        assertThatThrownBy(() -> service.offline("app1", null, "bob", "t1"))
                .hasMessageContaining("进行中");
    }

    /** 下线后线上快照为空：所有服务显示为待发布的新增，重新上线就是一次普通发布 */
    @Test
    void afterOfflineEveryServiceIsPendingAsAdded() {
        live(4, Map.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));

        assertThat(service.overview("app1", "t1").pendingKeys()).containsExactly("api");
    }

    @Test
    void rollbackIgnoresFeatureGate() {
        Map<String, Object> hpa = svc("1");
        hpa.put("autoscalingEnabled", true);
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", hpa), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);
        when(releases.selectMaxNo("app1")).thenReturn(3);
        Mockito.doAnswer(inv -> {
            ((PlatformAppExecution) inv.getArgument(0)).setId(78L);
            return 1;
        }).when(executions).insert(any());

        assertThat(service.rollback("app1", 1, null, "bob", "t1")).isEqualTo(78L);
    }

    @Test
    void rollbackSyncsUneditedServicesAndKeepsEditedOnes() {
        live(3, Map.of("api", svc("2"), "web", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1"), "web", svc("1")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("2"), false),     // 无未发布编辑：同步为旧快照
                row("web", svc("9"), false)));   // 有未发布编辑：保留
        when(services.updateWithVersion(any())).thenReturn(1);

        service.rollback("app1", 1, null, "bob", "t1");

        ArgumentCaptor<PlatformAppService> cap = ArgumentCaptor.forClass(PlatformAppService.class);
        verify(services).updateWithVersion(cap.capture());
        assertThat(cap.getValue().getServiceKey()).isEqualTo("api");
        assertThat(cap.getValue().getDesiredJson()).contains("\"imageTag\":\"1\"");
        assertThat(cap.getValue().getVersion()).isEqualTo(1);
        verify(services, never()).insert(any());
    }

    @Test
    void rollbackRebuildsRowsForServicesTheOldSnapshotHasButCurrentLacks() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1"), "job", svc("1"), "old", svc("1")), List.of());
        // job：行被硬删；old：留着已发布后被移除的待删除行
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("2"), false), row("old", svc("5"), true)));
        when(services.updateWithVersion(any())).thenReturn(1);

        service.rollback("app1", 1, null, "bob", "t1");

        ArgumentCaptor<PlatformAppService> ins = ArgumentCaptor.forClass(PlatformAppService.class);
        verify(services).insert(ins.capture());
        assertThat(ins.getValue().getServiceKey()).isEqualTo("job");
        assertThat(ins.getValue().getPendingDelete()).isFalse();
        assertThat(ins.getValue().getDesiredJson()).contains("\"imageTag\":\"1\"");
        ArgumentCaptor<PlatformAppService> upd = ArgumentCaptor.forClass(PlatformAppService.class);
        verify(services, Mockito.times(2)).updateWithVersion(upd.capture());
        PlatformAppService old = upd.getAllValues().stream()
                .filter(x -> "old".equals(x.getServiceKey())).findFirst().orElseThrow();
        assertThat(old.getPendingDelete()).isFalse();   // 复活：不再是待删除
        assertThat(old.getDesiredJson()).contains("\"imageTag\":\"1\"");
    }

    @Test
    void rollbackKeepsPendingDeleteOfAServiceThatIsStillLive() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), true)));

        service.rollback("app1", 1, null, "bob", "t1");

        verify(services, never()).updateWithVersion(any());   // 用户要删它的意图保留，继续显示待删除
        verify(services, never()).insert(any());
        verify(releases).insert(any());
    }

    @Test
    void rollbackRefusesWhenOldReleaseReferencesDeletedInstanceAndTouchesNothing() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1", "DB", "${db.host}")),
                List.of(mwDep("db", "mw1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(depRows.selectByApp("app1")).thenReturn(List.of(mwDep("db", "mw1")));
        when(middleware.statusOf("mw1")).thenReturn("DELETED");

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("db")
                .hasMessageContaining("已删除");
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());
        verify(services, never()).updateWithVersion(any());
        verify(services, never()).insert(any());
        verify(apps, never()).updateById(any());
    }

    @Test
    void rollbackIgnoresDeletedInstanceNobodyReferences() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1")), List.of(mwDep("cache", "mw9")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(middleware.statusOf("mw9")).thenReturn("DELETED");
        when(services.updateWithVersion(any())).thenReturn(1);

        service.rollback("app1", 1, null, "bob", "t1");
        verify(releases).insert(any());
    }

    @Test
    void rollbackRejectsBadSources() {
        live(3, Map.of("api", svc("2")));
        history(1, "FAILED", Map.of("api", svc("1")), List.of());
        history(3, "DEPLOYED", Map.of("api", svc("2")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(3);

        assertThatThrownBy(() -> service.rollback("app1", 99, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> service.rollback("app1", null, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))   // 从未成功上线
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("成功");
        assertThatThrownBy(() -> service.rollback("app1", 3, null, "bob", "t1"))   // 就是线上版本
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("线上");
        verify(releases, never()).insert(any());
    }

    @Test
    void rollbackRejectsWhileAnotherExecutionIsActive() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1")), List.of());
        PlatformAppExecution active = new PlatformAppExecution();
        active.setId(5L);
        active.setStatus("RUNNING");
        when(executions.selectActiveByApp("app1")).thenReturn(active);

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class);
        verify(releases, never()).insert(any());
    }

    @Test
    void rollbackRefusesToRebuildRowWhoseKeyIsNowADependency() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1"), "cache", svc("1")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(depRows.selectByApp("app1")).thenReturn(List.of(mwDep("cache", "mw1")));

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("cache");
        verify(releases, never()).insert(any());
        verify(services, never()).insert(any());
    }

    @Test
    void rollbackLosingOptimisticLockWritesNoRelease() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(services.updateWithVersion(any())).thenReturn(0);

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("冲突");
        verify(releases, never()).insert(any());
    }

    @Test
    void rollbackSupersedesInterruptedExecutionAndForgetsCredentialOnFailure() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);
        PlatformAppExecution old = new PlatformAppExecution();
        old.setId(5L);
        old.setStatus("INTERRUPTED");
        old.setReleaseNo(4);
        when(executions.selectActiveByApp("app1")).thenReturn(old);
        when(executions.supersedeInterrupted(ArgumentMatchers.eq(5L), any(), any())).thenReturn(1);
        Mockito.doAnswer(inv -> {
            ((PlatformAppExecution) inv.getArgument(0)).setId(66L);
            return 1;
        }).when(executions).insert(any());
        Mockito.doThrow(new IllegalStateException("db down")).when(apps).updateById(any());

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(IllegalStateException.class);
        verify(executions).supersedeInterrupted(ArgumentMatchers.eq(5L), any(), any());
        assertThat(credentials.getExecution(66L)).isNull();
    }

    @Test
    void rollbackOtherTenantCannotAccess() {
        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t2"))
                .isInstanceOf(CloudPlatformException.class);
        verify(releases, never()).insert(any());
    }

    // ---------- 回滚：第一轮修复 ----------

    private static final String TAG_2 = "\"imageTag\":\"2\"";

    @Test
    void rollbackToLiveReleaseIsAllowedWhenANewerReleaseFailed() {
        live(3, Map.of("api", svc("2")));
        history(3, "DEPLOYED", Map.of("api", svc("2")), List.of());
        history(4, "FAILED", Map.of("api", svc("3")), List.of());   // 4 在 HEALTH 失败，线上仍是 3
        when(releases.selectMaxNo("app1")).thenReturn(4);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("3"), false)));   // desired = 失败的 4
        when(services.updateWithVersion(any())).thenReturn(1);

        service.rollback("app1", 3, null, "bob", "t1");

        PlatformAppRelease r = inserted();
        assertThat(r.getType()).isEqualTo("ROLLBACK");
        assertThat(r.getSourceReleaseNo()).isEqualTo(3);
        assertThat(r.getReleaseNo()).isEqualTo(5);
    }

    @Test
    void desiredEqualToLatestReleaseSnapshotCountsAsUnedited() {
        // 线上 3；回滚到 1 的那次发布（5）失败了，desired 已被同步成 1 的配置
        live(3, Map.of("api", svc("2")));
        history(3, "DEPLOYED", Map.of("api", svc("2")), List.of());
        history(5, "FAILED", Map.of("api", svc("1")), List.of());
        when(releases.selectMaxNo("app1")).thenReturn(5);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);

        service.rollback("app1", 3, null, "bob", "t1");

        ArgumentCaptor<PlatformAppService> cap = ArgumentCaptor.forClass(PlatformAppService.class);
        verify(services).updateWithVersion(cap.capture());
        assertThat(cap.getValue().getDesiredJson()).contains(TAG_2);   // desired 回到 3 的配置
    }

    @Test
    void genuineEditDifferentFromLiveAndLatestIsPreserved() {
        live(3, Map.of("api", svc("2")));
        history(3, "DEPLOYED", Map.of("api", svc("2")), List.of());
        history(5, "FAILED", Map.of("api", svc("1")), List.of());
        when(releases.selectMaxNo("app1")).thenReturn(5);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("9"), false)));

        service.rollback("app1", 3, null, "bob", "t1");

        verify(services, never()).updateWithVersion(any());
        verify(releases).insert(any());
    }

    @Test
    void rollbackRejectsWhenReferencedDependencyWasRemoved() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1", "DB", "${db.host}")), List.of(mwDep("db", "mw1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(depRows.selectByApp("app1")).thenReturn(List.of());
        healthyInstance("mw1");

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("db")
                .hasMessageContaining("已被移除");
        verify(releases, never()).insert(any());
        verify(services, never()).updateWithVersion(any());
        verify(apps, never()).updateById(any());
    }

    @Test
    void rollbackRejectsWhenReferencedDependencyNowPointsToAnotherInstance() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1", "DB", "${db.host}")), List.of(mwDep("db", "mw1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(depRows.selectByApp("app1")).thenReturn(List.of(mwDep("db", "mw2")));
        healthyInstance("mw1");
        healthyInstance("mw2");

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("db")
                .hasMessageContaining("指向不同的实例或类型");
        verify(releases, never()).insert(any());
        verify(services, never()).updateWithVersion(any());
        verify(apps, never()).updateById(any());
    }

    @Test
    void rollbackRejectsWhenReferencedDependencyChangedTypeButKeptTheInstance() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1", "DB", "${db.host}")), List.of(mwDep("db", "mw1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        PlatformAppDependency external = mwDep("db", "mw1");
        external.setType("EXTERNAL");
        when(depRows.selectByApp("app1")).thenReturn(List.of(external));
        healthyInstance("mw1");

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("db")
                .hasMessageContaining("指向不同的实例或类型");
        verify(releases, never()).insert(any());
        verify(services, never()).updateWithVersion(any());
        verify(apps, never()).updateById(any());
    }

    @Test
    void rollbackSucceedsWhenReferencedDependencyStillMatches() {
        live(3, Map.of("api", svc("2")));
        history(1, "DEPLOYED", Map.of("api", svc("1", "DB", "${db.host}")), List.of(mwDep("db", "mw1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(depRows.selectByApp("app1")).thenReturn(List.of(mwDep("db", "mw1")));
        when(services.updateWithVersion(any())).thenReturn(1);
        healthyInstance("mw1");

        service.rollback("app1", 1, null, "bob", "t1");

        assertThat(inserted().getSourceReleaseNo()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ Harbor：新版本提示与拉取凭据

    @Test
    void selectingTheSuggestedTagPinsPreviewDeploymentAndPromotionSnapshot() {
        String digest = "sha256:" + "a".repeat(64);
        String ref = "2@" + digest;
        String image = "harbor.local/demo/x:" + ref;
        live(1, Map.of("api", svc("1")));
        PlatformAppService target = row("api", svc("1"), false);
        when(services.selectByApp("app1")).thenReturn(List.of(target));
        when(services.selectByKey("app1", "api")).thenReturn(target);
        when(services.updateWithVersion(any())).thenReturn(1);
        when(imageUpdates.newTags(any(), eq("t1"))).thenReturn(Map.of("api", ref));

        AppOverviewView.ServiceRow offered = service.overview("app1", "t1").services().getFirst();
        assertThat(offered.newTag()).isEqualTo("2");
        Map<String, String> images = Map.of("api", offered.newTagRef());
        AppReleasePreviewView preview = service.preview("app1", List.of("api"), images, "t1");
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.changes().getFirst().toImage()).isEqualTo(image);
        ArgumentCaptor<AppRenderRequestDTO> capture = ArgumentCaptor.forClass(AppRenderRequestDTO.class);
        verify(client).render(capture.capture());
        assertThat(capture.getValue().getSpec().getNodes().getFirst().getParams()).containsEntry("image", image);
        service.create("app1", List.of("api"), images, null, "bob", "t1");
        assertThat(AppPromotionPlan.digest(
                AppSnapshot.parse(createdSnapshot()).services().get("api"))).isEqualTo(digest);
    }

    @Test
    void overviewOffersNewTagOnlyForDeployedServicesAndOnlyProbesThem() {
        live(1, Map.of("api", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", svc("1"), false), row("job", svc("5"), false)));
        when(imageUpdates.newTags(any(), ArgumentMatchers.eq("t1")))
                .thenReturn(Map.of("api", "2"));

        AppOverviewView overview = service.overview("app1", "t1");

        assertThat(overview.services()).filteredOn(s -> s.key().equals("api"))
                .singleElement().satisfies(s -> assertThat(s.newTag()).isEqualTo("2"));
        assertThat(overview.services()).filteredOn(s -> s.key().equals("job"))
                .singleElement().satisfies(s -> assertThat(s.newTag()).isNull());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, AppImageUpdates.Probe>> cap = ArgumentCaptor.forClass(Map.class);
        verify(imageUpdates).newTags(cap.capture(), any());
        // 探的是线上的镜像（线上 tag 1）；未发布的 job 不探
        assertThat(cap.getValue()).containsOnlyKeys("api");
        assertThat(cap.getValue().get("api")).isEqualTo(new AppImageUpdates.Probe("harbor.local/demo/x", "1"));
    }

    @Test
    void overviewNeverFailsBecauseOfTheNewTagLookup() {
        live(1, Map.of("api", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        when(imageUpdates.newTags(any(), any())).thenThrow(new IllegalStateException("harbor exploded"));

        AppOverviewView overview = service.overview("app1", "t1");

        assertThat(overview.services()).hasSize(1);
        assertThat(overview.services().get(0).newTag()).isNull();
    }

    @SafeVarargs
    private AppSnapshot snapshotOf(Map<String, Object>... svcs) {
        Map<String, Object> all = new LinkedHashMap<>();
        for (int i = 0; i < svcs.length; i++) {
            all.put("s" + i, svcs[i]);
        }
        return AppSnapshot.parse(JSON.writeValueAsString(Map.of("services", all, "dependencies", List.of())));
    }

    private static Object pullSecretsOf(AppRenderRequestDTO req) {
        return req.getSpec().getNodes().get(0).getParams().get("imagePullSecrets");
    }

    @Test
    void renderTakesImagePullSecretsOnlyFromTheSnapshot() {
        Map<String, Object> custom = svc("1");
        custom.put("imagePullSecrets", List.of("mine"));

        assertThat(pullSecretsOf(pipeline.buildRequest(app, 1, snapshotOf(svc("1"))))).isNull();
        assertThat(pullSecretsOf(pipeline.buildRequest(app, 1, snapshotOf(custom)))).isEqualTo(List.of("mine"));
    }

    @Test
    void anUnselectedLiveServiceRendersIdenticalParamsAcrossReleases() {
        // 平台 Harbor 镜像、没设 imagePullSecrets：渲染不得因 Harbor 状态而多出东西（否则未勾选的服务也会被重启）
        Map<String, Object> d = svc("1");
        AppRenderRequestDTO r1 = pipeline.buildRequest(app, 1, snapshotOf(d));
        AppRenderRequestDTO r2 = pipeline.buildRequest(app, 2, snapshotOf(d));

        assertThat(r2.getSpec().getNodes().get(0).getParams()).isEqualTo(r1.getSpec().getNodes().get(0).getParams());
        assertThat(r1.getSpec().getNodes().get(0).getParams()).doesNotContainKey("imagePullSecrets");
    }

    @Test
    void buildRequestOmitsRawOtelMeshKeys() {
        Map<String, Object> d = svc("1");
        d.put("otel", Map.of("language", "java", "logs", false));
        AppSnapshot snap = new AppSnapshot(new TreeMap<>(Map.of("s0", d)), List.of(),
                new LinkedHashMap<>(Map.of("tracing", true, "mesh", Map.of("mode", "l4"))));
        Map<String, Object> params = pipeline.buildRequest(app, 1, snap).getSpec().getNodes().get(0).getParams();

        assertThat(params).doesNotContainKeys("otel", "mesh")
                .containsEntry("podLabels", Map.of("istio.io/dataplane-mode", "ambient"))
                .containsEntry("serviceLabels", Map.of("istio.io/use-waypoint", "none"))   // L4：显式不走 waypoint
                .containsKey("podAnnotations");
        assertThat(params.get("extraEnv")).isEqualTo(List.of(Map.of("name", "OTEL_SERVICE_NAME", "value", "shop-s0")));
    }

    @Test
    void appTracingSkipsServicesWithoutLanguageAndWaypointSkipsWorkers() {
        Map<String, Object> java = svc("1");
        java.put("otel", Map.of("language", "java", "logs", false));
        Map<String, Object> nginx = svc("1");
        Map<String, Object> worker = svc("1");
        worker.remove("port");
        AppSnapshot snap = new AppSnapshot(new TreeMap<>(Map.of("a", java, "b", nginx, "c", worker)),
                List.of(), new LinkedHashMap<>(Map.of("tracing", true, "sampling", 30,
                        "mesh", Map.of("mode", "l7", "waypoint", "wp"))));
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        pipeline.buildRequest(app, 1, snap).getSpec().getNodes().forEach(n -> byKey.put(n.getKey(), n.getParams()));

        assertThat(byKey.get("a")).containsKey("podAnnotations");
        assertThat(byKey.get("b")).doesNotContainKeys("podAnnotations", "extraEnv");   // 没选语言：不追踪
        assertThat(byKey.get("c")).doesNotContainKey("serviceLabels");                // 没端口：没有 Service
        for (String k : List.of("a", "b", "c")) {
            assertThat(byKey.get(k)).containsEntry("podLabels", Map.of("istio.io/dataplane-mode", "ambient"));
        }
        assertThat(byKey.get("a")).containsEntry("serviceLabels", Map.of("istio.io/use-waypoint", "wp"));
    }

    private void liveWithApp(int no, Map<String, Map<String, Object>> liveServices, Map<String, Object> appSettings) {
        app.setLiveReleaseNo(no);
        PlatformAppRelease r = new PlatformAppRelease();
        r.setReleaseNo(no);
        r.setStatus("DEPLOYED");
        r.setSnapshotJson(new AppSnapshot(new TreeMap<>(liveServices), List.of(),
                new LinkedHashMap<>(appSettings)).toJson());
        r.setObjectsJson("[]");
        when(releases.selectByNo("app1", no)).thenReturn(r);
    }

    private PlatformAppRelease oldRelease() {
        PlatformAppRelease old = new PlatformAppRelease();
        old.setReleaseNo(1);
        old.setStatus("DEPLOYED");
        old.setSnapshotJson(new AppSnapshot(new TreeMap<>(Map.of("api", svc("1"))), List.of()).toJson());
        when(releases.selectByNo("app1", 1)).thenReturn(old);
        return old;
    }

    @Test
    void appSettingsChangeIsPendingAndOnlyShipsWhenPicked() {
        live(1, Map.of("api", svc("1")));
        app.setSettingsJson("{\"tracing\":true}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(1);

        AppReleasePreviewView v = service.preview("app1", List.of(), Map.of(), "t1");
        assertThat(v.pendingKeys()).containsExactly("@app", "api");
        assertThat(v.changes()).anySatisfy(c -> {
            assertThat(c.key()).isEqualTo("@app");
            assertThat(c.fields()).containsExactly("tracing");
        });

        service.create("app1", List.of("api"), Map.of(), null, "bob", "t1");
        assertThat(JSON.readTree(createdSnapshot()).has("app")).isFalse();   // 没勾选：沿用线上（空）
    }

    @Test
    void pickingAppSettingsAloneShipsThemWithLiveServices() {
        live(1, Map.of("api", svc("1")));
        app.setSettingsJson("{\"tracing\":true,\"sampling\":10}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(1);

        service.create("app1", List.of("@app"), Map.of(), null, "bob", "t1");

        AppSnapshot snap = AppSnapshot.parse(createdSnapshot());
        assertThat(snap.app()).isEqualTo(Map.of("tracing", true, "sampling", 10));
        assertThat(snap.services().get("api").get("imageTag")).isEqualTo("1");   // 服务未勾选：仍是线上
    }

    /** 选中应用设置时全部服务都要按新设置重新渲染，但未选中的服务仍使用线上配置。 */
    @Test
    void selectedSettingsInvalidateRetainedManifestWithoutPublishingServiceDrafts() {
        live(1, Map.of("api", svc("1")));
        releases.selectByNo("app1", 1).setManifest("online");
        app.setSettingsJson("{\"tracing\":true}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("draft"), false)));

        AppReleasePreviewView preview = service.preview("app1", List.of("@app"), Map.of(), "t1");
        assertThat(preview.pendingKeys()).containsExactly("@app", "api");
        assertThat(preview.problems()).isEmpty();
        service.create("app1", List.of("@app"), Map.of(), null, "bob", "t1");
        AppSnapshot snapshot = AppSnapshot.parse(createdSnapshot());
        assertThat(snapshot.retained()).isEmpty();
        assertThat(snapshot.publishing().get("api")).containsEntry("imageTag", "1");
        assertThat(snapshot.app()).containsEntry("tracing", true);
    }

    @Test
    void pickingUnchangedAppSettingsIsAnError() {
        liveWithApp(1, Map.of("api", svc("1")), Map.of("tracing", true));
        app.setSettingsJson("{\"tracing\":true}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        assertThatThrownBy(() -> service.create("app1", List.of("@app"), Map.of(), null, "bob", "t1"))
                .hasMessageContaining("应用设置没有待发布的改动");
        assertThat(service.overview("app1", "t1").pendingKeys()).isEmpty();
    }

    @Test
    void offlineKeepsAppSettingsInTheSnapshot() {
        liveWithApp(3, Map.of("api", svc("2")), Map.of("tracing", true));
        app.setSettingsJson("{\"tracing\":true}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(3);
        service.offline("app1", null, "bob", "t1");
        assertThat(AppSnapshot.parse(inserted().getSnapshotJson()).app()).isEqualTo(Map.of("tracing", true));
    }

    @Test
    void rollbackSyncsUneditedAppSettings() {
        liveWithApp(3, Map.of("api", svc("2")), Map.of("tracing", true));
        oldRelease();
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);
        when(releases.selectMaxNo("app1")).thenReturn(3);
        when(apps.updateSettings(any(), any(), any(), any())).thenReturn(1);

        app.setSettingsJson("{\"tracing\":true}");   // = 线上：同步为旧快照（空）
        app.setSettingsVersion(2);
        service.rollback("app1", 1, null, "bob", "t1");
        verify(apps).updateSettings(ArgumentMatchers.eq("app1"), ArgumentMatchers.isNull(),
                ArgumentMatchers.eq(2), any());
    }

    @Test
    void rollbackKeepsEditedAppSettings() {
        liveWithApp(3, Map.of("api", svc("2")), Map.of("tracing", true));
        oldRelease();
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("2"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);
        when(releases.selectMaxNo("app1")).thenReturn(3);

        app.setSettingsJson("{\"mesh\":{\"mode\":\"l4\"}}");   // 有未发布编辑：保留
        service.rollback("app1", 1, null, "bob", "t1");
        verify(apps, never()).updateSettings(any(), any(), any(), any());
    }

    @Test
    void buildRequestUnchangedWithoutBlocks() {
        Map<String, Object> params = pipeline.buildRequest(app, 1, snapshotOf(svc("1"))).getSpec().getNodes().get(0).getParams();
        assertThat(params).doesNotContainKeys("podAnnotations", "podLabels", "serviceLabels", "extraEnv", "logMountDir");
    }

    @Test
    void rollbackRendersTheOldSnapshotsListExactly() {
        Map<String, Object> d = svc("1");
        d.put("imagePullSecrets", List.of("mine", "platform-registry-pull"));
        PlatformAppRelease old = new PlatformAppRelease();
        old.setReleaseNo(3);
        old.setSnapshotJson(JSON.writeValueAsString(
                Map.of("services", Map.of("api", d), "dependencies", List.of())));

        assertThat(pullSecretsOf(pipeline.build(app, old))).isEqualTo(List.of("mine", "platform-registry-pull"));
    }

    private void healthyInstance(String instanceId) {
        when(middleware.statusOf(instanceId)).thenReturn("READY");
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setInfo(ConnInfo.of("mysql", "db.demo.svc", 3306).build());
        when(middleware.connection(instanceId, "t1")).thenReturn(dto);
    }

    // ---------------------------------------------------------------- 配置文件

    @Test
    @SuppressWarnings("unchecked")
    void renderResolvesConfigFileReferencesIntoParams() {
        Map<String, Object> d = svc("1");
        d.put("configFiles", List.of(Map.of("path", "/etc/app.yaml", "content", "peer: ${s1.url}\n")));
        Map<String, Object> peer = svc("1");

        AppRenderRequestDTO req = pipeline.buildRequest(app, 1, snapshotOf(d, peer));

        assertThat((List<Map<String, Object>>) req.getSpec().getNodes().get(0).getParams().get("configFiles"))
                .containsExactly(Map.of("path", "/etc/app.yaml", "content", "peer: http://shop-s1:8080\n"));
        assertThat(req.getSpec().getNodes().get(1).getParams()).doesNotContainKey("configFiles");
    }

    @Test
    void renderRejectsAConfigFileThatReferencesACredentialEvenIfItSlippedIntoASnapshot() {
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setAppId("app1");
        dep.setDepKey("db");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("mw1");
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setInfo(ConnInfo.of("mysql", "db.demo.svc", 3306).secret("db-sec", "user", "pass").build());
        when(middleware.connection("mw1", "t1")).thenReturn(dto);
        Map<String, Object> d = svc("1");
        d.put("configFiles", List.of(Map.of("path", "/etc/app.yaml", "content", "pw: ${db.password}")));
        AppSnapshot snapshot = AppSnapshot.parse(JSON.writeValueAsString(Map.of(
                "services", Map.of("api", d), "dependencies", List.of(Map.of(
                        "key", "db", "type", "MIDDLEWARE", "instanceId", "mw1")))));

        assertThatThrownBy(() -> pipeline.buildRequest(app, 1, snapshot))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("${db.password}");
        assertThat(pipeline.problems(app, snapshot)).anySatisfy(p -> assertThat(p).contains("api"));
    }

    // ---------- 入口灰度的锁（2026-11-09） ----------

    private static Map<String, Object> gw(String tag) {
        Map<String, Object> m = svc(tag);
        m.put("expose", "gateway-http");
        return m;
    }

    private static Map<String, Object> canaryOf(Map<String, Object> stable, String tag) {
        return AppCanary.with(stable, new AppCanary.Spec(
                gw(tag), 1, 10, new AppCanary.Header("x-canary", "true")));
    }

    @Test
    void createRejectsSelectingAServiceInCanary() {
        live(3, Map.of("api", canaryOf(gw("1"), "2")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("5"), false)));

        assertThatThrownBy(() -> service.create("app1", List.of("api"), Map.of(), null, "bob", "t1"))
                .hasMessageContaining("灰度中");
        verify(releases, never()).insert(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void releasingAnotherServiceKeepsTheCanaryBlock() {
        Map<String, Object> api = canaryOf(gw("1"), "2");
        live(3, Map.of("api", api, "web", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("1"), false), row("web", svc("2"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(3);

        service.create("app1", List.of("web"), Map.of(), null, "bob", "t1");

        AppSnapshot next = AppSnapshot.parse(inserted().getSnapshotJson());
        assertThat(JSON.writeValueAsString(next.services().get("api"))).isEqualTo(JSON.writeValueAsString(
                JSON.convertValue(api, Map.class)));
        assertThat(next.services().get("web")).containsEntry("imageTag", "2");
    }

    @Test
    void rollbackAndOfflineRejectWhileAnyServiceIsInCanary() {
        live(3, Map.of("api", canaryOf(gw("1"), "2")));
        history(1, "DEPLOYED", Map.of("api", gw("0")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("1"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(3);

        assertThatThrownBy(() -> service.rollback("app1", 1, null, "bob", "t1")).hasMessageContaining("灰度");
        assertThatThrownBy(() -> service.offline("app1", null, "bob", "t1")).hasMessageContaining("灰度");
        verify(releases, never()).insert(any());
    }

    @Test
    void rollbackToASnapshotWithCanaryStripsIt() {
        live(3, Map.of("api", gw("3")));
        history(1, "DEPLOYED", Map.of("api", canaryOf(gw("1"), "2")), List.of());
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("3"), false)));
        when(services.updateWithVersion(any())).thenReturn(1);
        when(releases.selectMaxNo("app1")).thenReturn(3);

        service.rollback("app1", 1, null, "bob", "t1");

        AppSnapshot next = AppSnapshot.parse(inserted().getSnapshotJson());
        assertThat(next.services().get("api")).doesNotContainKey(AppCanary.KEY)
                .containsEntry("imageTag", "1");
        ArgumentCaptor<PlatformAppService> w = ArgumentCaptor.forClass(PlatformAppService.class);
        verify(services).updateWithVersion(w.capture());
        assertThat(w.getValue().getDesiredJson()).doesNotContain("canary");
    }

    @Test
    void overviewPendingIgnoresCanary() {
        live(3, Map.of("api", canaryOf(gw("1"), "2")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("1"), false)));

        AppOverviewView.ServiceRow s = service.overview("app1", "t1").services().get(0);
        assertThat(s.pending()).isNull();
    }

    @Test
    void overviewCarriesCanaryWeightImageAndState() {
        Map<String, Object> api = AppCanary.with(gw("1"),
                new AppCanary.Spec(gw("2"), 2, 30,
                        new AppCanary.Header("x-canary", "true")));
        live(1, Map.of("api", api, "web", svc("1")));
        PlatformAppRelease r = releases.selectByNo("app1", 1);
        r.setObjectsJson("[{\"kind\":\"Deployment\",\"namespace\":\"ns\",\"name\":\"shop-api\"},"
                + "{\"kind\":\"Deployment\",\"namespace\":\"ns\",\"name\":\"shop-api-canary\"}]");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("1"), false), row("web", svc("1"), false)));
        AppObjectStatusDTO stable = new AppObjectStatusDTO();
        stable.setKind("Deployment");
        stable.setName("shop-api");
        stable.setState("READY");
        AppObjectStatusDTO canary = new AppObjectStatusDTO();
        canary.setKind("Deployment");
        canary.setName("shop-api-canary");
        canary.setState("READY");
        AppStatusResultDTO result = new AppStatusResultDTO();
        result.setObjects(List.of(stable, canary));
        when(client.status(any())).thenReturn(result);

        List<AppOverviewView.ServiceRow> rows = service.overview("app1", "t1").services();

        AppOverviewView.Canary c = rows.stream().filter(x -> x.key().equals("api")).findFirst().orElseThrow().canary();
        assertThat(c.weight()).isEqualTo(30);
        assertThat(c.image()).endsWith(":2");
        assertThat(c.replicas()).isEqualTo(2);
        assertThat(c.headerName()).isEqualTo("x-canary");
        assertThat(c.state()).isEqualTo("READY");
        assertThat(c.external()).isTrue();
        assertThat(rows.stream().filter(x -> x.key().equals("web")).findFirst().orElseThrow().canary()).isNull();
    }

    // ---------- 内部灰度：网格锁（2026-11-09） ----------

    private Map<String, Map<String, Object>> canaryLive() {
        Map<String, Object> api = AppCanary.with(gw("1"),
                new AppCanary.Spec(gw("2"), 1, 10, null));
        return Map.of("api", api, "web", svc("1"));
    }

    @Test
    void releasingAppSettingsThatChangeL7IsRejectedDuringCanary() {
        liveWithApp(1, canaryLive(), Map.of("mesh", Map.of("mode", "l7", "waypoint", "wp")));
        app.setSettingsJson("{\"mesh\":{\"mode\":\"l4\"}}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("1"), false), row("web", svc("1"), false)));
        assertThatThrownBy(() -> service.create("app1", List.of("@app"), Map.of(), null, "bob", "t1"))
                .hasMessageContaining("先全量或回退再改网格");
    }

    /** 保持 L7 模式但切换 waypoint 仍影响灰度。灰度服务阻断原因优先于无改动提示。 */
    @Test
    void canaryAndWaypointErrorsFollowSelectedKeysAndAreNeverSubmitted() {
        liveWithApp(1, canaryLive(), Map.of("mesh", Map.of("mode", "l7", "waypoint", "wp")));
        app.setSettingsJson("{\"mesh\":{\"mode\":\"l7\",\"waypoint\":\"other\"}}");
        when(services.selectByApp("app1")).thenReturn(List.of(
                row("api", gw("1"), false), row("web", svc("1"), false)));
        List<String> selected = List.of("api", "@app", "web");

        AppReleasePreviewView preview = service.preview("app1", selected, Map.of(), "t1");
        assertThat(preview.problems()).containsExactly(
                "服务 api 灰度中，先全量或回退", "有服务在灰度（api），先全量或回退再改网格", "服务 web 没有待发布的改动");
        assertThatThrownBy(() -> service.create("app1", selected, Map.of(), null, "bob", "t1"))
                .hasMessage(String.join("；", preview.problems()));
        verify(client, never()).render(any());
        verify(releases, never()).insert(any());
        verify(executions, never()).insert(any());
    }

    @Test
    void releasingAppSettingsTracingOnlyIsAllowedDuringCanary() {
        // L4 → L4 + tracing：网格 L7 性质不变（L7→L7 不变的情形由 AppServiceConfigServiceTest 覆盖；
        // 这里用 L4 避开发布前 waypoint 存在性校验，那个 mock 没有 waypoint）
        liveWithApp(1, canaryLive(), Map.of("mesh", Map.of("mode", "l4")));
        app.setSettingsJson("{\"tracing\":true,\"mesh\":{\"mode\":\"l4\"}}");
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", gw("1"), false), row("web", svc("1"), false)));
        when(releases.selectMaxNo("app1")).thenReturn(1);
        service.create("app1", List.of("@app"), Map.of(), null, "bob", "t1");
        assertThat(AppSnapshot.parse(createdSnapshot()).app()).containsEntry("tracing", true);
    }

    /** 响应中途异常时保留已收集的工作负载和同名 Service，整批降级后不再处理后面的对象。 */
    @Test
    void partialStatusFailureKeepsEarlierResultsAndLeavesRemainingWorkloadsUnknown() {
        live(1, Map.of("api", svc("1"), "worker", svc("1")));
        releases.selectByNo("app1", 1).setObjectsJson("""
                [{"kind":"StatefulSet","namespace":"ns","name":"shop-api"},
                 {"kind":"Service","namespace":"ns","name":"shop-api"},
                 {"kind":"Deployment","namespace":"ns","name":"shop-worker"}]
                """);
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false), row("worker", svc("1"), false)));
        AppObjectStatusDTO stateful = new AppObjectStatusDTO();
        stateful.setKind("StatefulSet");
        stateful.setName("shop-api");
        stateful.setState("FAILED");
        stateful.setPodIssues(List.of("未就绪"));
        AppObjectStatusDTO port = new AppObjectStatusDTO();
        port.setKind("Service");
        port.setName("shop-api");
        port.setState("READY");
        port.setNodePort(31001);
        AppObjectStatusDTO later = new AppObjectStatusDTO();
        later.setKind("Deployment");
        later.setName("shop-worker");
        later.setState("READY");
        AppStatusResultDTO result = new AppStatusResultDTO();
        result.setObjects(Arrays.asList(stateful, port, null, later));
        when(client.status(any())).thenReturn(result);

        List<AppOverviewView.ServiceRow> rows = service.overview("app1", "t1").services();

        assertThat(rows).filteredOn(item -> "api".equals(item.key())).singleElement().satisfies(item -> {
            assertThat(item.state()).isEqualTo("FAILED");
            assertThat(item.nodePort()).isEqualTo(31001);
            assertThat(item.podIssues()).containsExactly("未就绪");
        });
        assertThat(rows).filteredOn(item -> "worker".equals(item.key())).singleElement()
                .satisfies(item -> assertThat(item.state()).isEqualTo("UNKNOWN"));
        verify(client).status(any());
    }

    /** 无线上对象时跳过查询，已有对象但执行面没有返回状态时仍显示 UNKNOWN。 */
    @Test
    void missingLiveStatusDoesNotInventAPortOrPodIssues() {
        live(1, Map.of("api", svc("1")));
        when(services.selectByApp("app1")).thenReturn(List.of(row("api", svc("1"), false)));
        PlatformAppRelease release = releases.selectByNo("app1", 1);
        release.setObjectsJson("[]");
        service.overview("app1", "t1");
        verify(client, never()).status(any());

        release.setObjectsJson("[{\"kind\":\"Deployment\",\"namespace\":\"ns\",\"name\":\"shop-api\"}]");
        when(client.status(any())).thenReturn(null, new AppStatusResultDTO());
        for (int attempt = 0; attempt < 2; attempt++) {
            AppOverviewView.ServiceRow item = service.overview("app1", "t1").services().getFirst();
            assertThat(item.state()).isEqualTo("UNKNOWN");
            assertThat(item.nodePort()).isNull();
            assertThat(item.podIssues()).isEmpty();
        }
        verify(client, times(2)).status(any());
    }
}

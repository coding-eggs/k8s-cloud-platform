package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.data.mapper.system.*;
import com.coding.data.models.system.*;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sServerUnauthorizedException;
import com.coding.platformapi.models.AppPromotionRequest;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.*;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证跨集群晋级时历史发布和目标资源的选择。 */
class AppPromotionServiceTest {
    private static final String TAG = "build@sha256:" + "f".repeat(64);
    private final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    private final PlatformAppReleaseMapper releases = mock(PlatformAppReleaseMapper.class);
    private final PlatformAppServiceMapper services = mock(PlatformAppServiceMapper.class);
    private final PlatformAppDependencyMapper deps = mock(PlatformAppDependencyMapper.class);
    private final PlatformAppExecutionMapper executions = mock(PlatformAppExecutionMapper.class);
    private final AppDependencyService dependencyService = mock(AppDependencyService.class);
    private final AppReleasePipeline pipeline = mock(AppReleasePipeline.class);
    private final AppFeatureGate gate = mock(AppFeatureGate.class);
    private final K8sAppClient k8s = mock(K8sAppClient.class);
    private final AppReleaseService launcher = new AppReleaseService(apps, services, deps, releases, executions,
            dependencyService, pipeline, mock(AppReleaseExecutor.class), new ApplicationDeployCredentials(),
            new AppExecutionLease("test"), k8s, mock(AppImageUpdates.class), mock(PlatformTransactionManager.class),
            gate, mock(IngressPortService.class), mock(AppCopyBindings.class), mock(ReleaseArtifactLookup.class));
    private final AppPromotionService service = new AppPromotionService(apps, releases, services, deps, launcher,
            pipeline, dependencyService, gate, k8s);
    private PlatformApplication target;
    private PlatformAppRelease source;
    private PlatformAppService draft;

    @BeforeEach void setup() {
        app("dev", "cluster-1", "ns-dev", 5);
        target = app("prod", "cluster-2", "ns-prod", 11);
        source = release("dev", 3, TAG);
        release("prod", 11, "old");
        draft = new PlatformAppService();
        draft.setServiceKey("api");
        draft.setId(7L);
        draft.setVersion(2);
        draft.setDesiredJson(AppSnapshot.JSON.writeValueAsString(AppReleaseServiceTest.svc("old")));
        when(services.selectByApp("prod")).thenReturn(List.of(draft));
        when(services.selectByAppForUpdate("prod")).thenReturn(List.of(draft));
        when(services.updateWithVersion(any())).thenReturn(1);
        when(releases.selectMaxNo("prod")).thenReturn(14);
        when(releases.selectPromotionExecution(anyString(), anyString())).thenReturn(null);
        when(gate.release(any(), any(), any(), any())).thenReturn(new AppFeatureGate.Report(List.of(), List.of()));
        when(k8s.render(any())).thenReturn(new AppRenderResultDTO());
        when(executions.insert(any())).thenAnswer(invocation -> {
            invocation.<PlatformAppExecution>getArgument(0).setId(42L);
            return 1;
        });
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("Authorization", "Bearer test-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }

    @AfterEach void clear() {
        RequestContextHolder.resetRequestAttributes();
    }

    private PlatformApplication app(String id, String cluster, String ns, int no) {
        PlatformApplication app = new PlatformApplication();
        app.setId(id);
        app.setTenantId("tenant");
        app.setClusterId(cluster);
        app.setNamespace(ns);
        app.setLiveReleaseNo(no);
        when(apps.selectById(id)).thenReturn(app);
        when(apps.selectAccessibleById(id, "tenant")).thenReturn(app);
        when(apps.selectByIdForUpdate(id)).thenReturn(app);
        return app;
    }

    private PlatformAppRelease release(String id, int no, String tag) {
        PlatformAppRelease release = new PlatformAppRelease();
        release.setAppId(id);
        release.setReleaseNo(no);
        release.setStatus("DEPLOYED");
        release.setSnapshotJson(new AppSnapshot(Map.of("api", AppReleaseServiceTest.svc(tag)), List.of()).toJson());
        when(releases.selectByNo(id, no)).thenReturn(release);
        return release;
    }

    private AppPromotionRequest request(String token) {
        return new AppPromotionRequest("tenant", "dev", 3, "prod", List.of("api"), Map.of(), token, "验收");
    }

    @Test void crossClusterHistoricalReleaseCreatesIndependentAuditableExecutionAndRetryReturnsIt() {
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        assertThat(preview.problems()).isEmpty();
        assertThat(service.create(request(preview.previewToken()), "tenant", "alice")).isEqualTo(42L);
        ArgumentCaptor<PlatformAppRelease> captured = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(captured.capture());
        PlatformAppRelease created = captured.getValue();
        assertThat(created.getAppId()).isEqualTo("prod");
        assertThat(created.getReleaseNo()).isEqualTo(15);
        assertThat(created.getSourceAppId()).isEqualTo("dev");
        assertThat(created.getSourceReleaseNo()).isEqualTo(3);
        assertThat(created.getType()).isEqualTo("PROMOTION");
        assertThat(created.getCreatedBy()).isEqualTo("alice");
        assertThat(created.getPromotionServices()).isEqualTo("[\"api\"]");
        assertThat(created.getSnapshotJson()).contains(TAG);
        when(releases.selectPromotionExecution("prod", created.getPromotionKey())).thenReturn(42L);
        target.setLiveReleaseNo(15);
        assertThat(service.create(request(preview.previewToken()), "tenant", "alice")).isEqualTo(42L);
        verify(executions, times(1)).insert(any());
    }

    /** 未选服务独占的依赖不可用，不应阻塞本次晋级。提交后仍保留它的线上配置和清单范围。 */
    @Test
    void previewAndSubmissionOnlyPublishSelectedServices() {
        PlatformAppRelease online = releases.selectByNo("prod", 11);
        online.setManifest("previous-manifest");
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setDepKey("offline");
        dep.setType("EXTERNAL");
        dep.setExternalJson("{\"host\":\"offline\"}");
        online.setSnapshotJson(new AppSnapshot(Map.of("api", AppReleaseServiceTest.svc("old"),
                "side", AppReleaseServiceTest.svc("keep", "DB", "${offline.host}")), List.of(dep)).toJson());

        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        assertThat(preview.problems()).isEmpty();
        assertThat(service.create(request(preview.previewToken()), "tenant", "alice")).isEqualTo(42L);
        ArgumentCaptor<PlatformAppRelease> created = ArgumentCaptor.forClass(PlatformAppRelease.class);
        verify(releases).insert(created.capture());
        AppSnapshot submitted = AppSnapshot.parse(created.getValue().getSnapshotJson());
        assertThat(submitted.retainedNodes()).containsExactly("side");
        assertThat(submitted.publishing()).containsOnlyKeys("api");
        verify(dependencyService, times(2)).notReady(List.of());
    }

    /** 渲染异常仍阻断预览和提交，两条路径都不能透出异常中的内部地址。 */
    @Test void renderFailureRemainsBlockingWithoutExposingTechnicalDetails() {
        when(k8s.render(any())).thenThrow(new IllegalStateException("https://internal/secret-marker"));
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        assertThat(preview.problems()).singleElement().asString().contains("预检").doesNotContain("secret-marker");
        assertThatThrownBy(() -> service.create(request(preview.previewToken()), "tenant", "alice"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("预检")
                .hasMessageNotContaining("secret-marker");
        verify(executions, never()).insert(any());
    }

    /** 预检不能因远端异常被包装为业务异常，就把不受控的技术文案写入预览。 */
    @Test void previewKeepsPermissionReasonWithoutRemoteExceptionText() {
        when(k8s.render(any())).thenThrow(new CloudPlatformException(403, "secret-marker"));
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        assertThat(preview.problems()).singleElement().asString().contains("权限").doesNotContain("secret-marker");
        assertThatThrownBy(() -> service.create(request(preview.previewToken()), "tenant", "alice"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(403);
                    assertThat(error.getMsg()).contains("权限").doesNotContain("secret-marker");
                });
        verify(executions, never()).insert(any());
    }

    /** HTTP 401 的专有类型和业务码不能被预检转换为普通预检失败。 */
    @Test void remoteAuthFailureKeepsItsTypeAndCodeOnSubmission() {
        when(k8s.render(any())).thenThrow(new K8sServerUnauthorizedException(4003, "secret-marker"));
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        assertThat(preview.problems()).singleElement().asString().contains("认证").doesNotContain("secret-marker");
        assertThatThrownBy(() -> service.create(request(preview.previewToken()), "tenant", "alice"))
                .isInstanceOfSatisfying(K8sServerUnauthorizedException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(4003);
                    assertThat(error.getMsg()).contains("认证").doesNotContain("secret-marker");
                });
        verify(executions, never()).insert(any());
    }

    /** 已有发布是需要操作者处理的业务阻塞，仍需在预览给出原因。 */
    @Test void activeReleaseStillExplainsWhyPromotionIsBlocked() {
        PlatformAppExecution running = new PlatformAppExecution();
        running.setStatus("RUNNING");
        when(executions.selectActiveByApp("prod")).thenReturn(running);
        assertThat(service.preview(request(null), "tenant").problems())
                .anySatisfy(problem -> assertThat(problem).contains("进行中的发布"));
        verify(k8s, never()).render(any());
    }

    @Test void conflictAfterPromotionPreviewPreservesNodePortCode() {
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        when(pipeline.validate(eq(target), any())).thenThrow(new CloudPlatformException(10054, "端口已预留"));

        assertThatThrownBy(() -> service.create(request(preview.previewToken()), "tenant", "alice"))
                .isInstanceOfSatisfying(CloudPlatformException.class, ex -> assertThat(ex.getCode()).isEqualTo(10054))
                .hasMessage("端口已预留");
        verify(executions, never()).insert(any());
    }

    @Test void locksBeforeRecheckingSameRequestCommittedByAnotherReplica() {
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        when(releases.selectPromotionExecution(eq("prod"), anyString())).thenReturn(null, 43L);
        assertThat(service.create(request(preview.previewToken()), "tenant", "alice")).isEqualTo(43L);
        verify(apps).selectByIdForUpdate("prod");
        verify(releases, never()).insert(any());
        verify(services, never()).updateWithVersion(any());
    }

    @Test void draftEditedDuringClusterPreflightRequiresFreshPreview() {
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        PlatformAppService changed = new PlatformAppService();
        changed.setId(draft.getId());
        changed.setServiceKey(draft.getServiceKey());
        changed.setVersion(draft.getVersion() + 1);
        when(services.selectByAppForUpdate("prod")).thenReturn(List.of(changed));
        assertThatThrownBy(() -> service.create(request(preview.previewToken()), "tenant", "alice"))
                .hasMessageContaining("重新预览");
        verify(releases, never()).insert(any());
        verify(services, never()).updateWithVersion(any());
    }

    @Test void previewListsUnselectedDraftsAndApplicationSettingsWithoutPublishingThem() {
        target.setSettingsJson("{\"mesh\":{\"enabled\":true}}");
        PlatformAppService staged = new PlatformAppService();
        staged.setServiceKey("worker");
        staged.setDesiredJson(AppSnapshot.JSON.writeValueAsString(AppReleaseServiceTest.svc("next")));
        when(services.selectByApp("prod")).thenReturn(List.of(draft, staged));
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        assertThat(preview.problems()).isEmpty();
        assertThat(preview.pendingKeys()).containsExactly("@app", "worker");
        assertThat(preview.services()).hasSize(1);
        verify(executions, never()).insert(any());
    }

    @Test void disallowsCrossTenantTargetEvenForPlatformAdmin() {
        target.setTenantId("other");
        assertThatThrownBy(() -> service.preview(request(null), null)).hasMessageContaining("不存在");
        verifyNoInteractions(k8s);
    }

    @Test void adminCannotPromoteAnUnassignedHistoricalApplication() {
        apps.selectById("dev").setTenantId(null);
        target.setTenantId(null);
        assertThatThrownBy(() -> service.options(request(null), null)).hasMessageContaining("绑定租户");
        assertThatThrownBy(() -> service.preview(request(null), null)).hasMessageContaining("绑定租户");
        verify(apps, never()).selectByTenant(any(), any());
        verifyNoInteractions(k8s);
    }

    @Test void failedHistoricalReleaseAndNonRenderingTargetAreBlocked() {
        source.setStatus("FAILED");
        assertThatThrownBy(() -> service.options(request(null), "tenant")).hasMessageContaining("成功上线");
        source.setStatus("DEPLOYED");
        when(k8s.render(any())).thenThrow(new IllegalStateException("渲染不可用"));
        AppPromotionService.Preview preview = service.preview(request(null), "tenant");
        assertThat(preview.problems()).anyMatch(p -> p.contains("渲染不可用"));
        assertThatThrownBy(() -> service.create(request(preview.previewToken()), "tenant", "alice"))
                .hasMessageContaining("渲染不可用");
        verify(executions, never()).insert(any());
    }

    /** 目标已发布的外部连接有草稿变更时沿用线上值，同时报告消失的引用和后续校验结果。 */
    @Test void preflightCollectsProblemsAndWarningsInCheckOrderBeforeSkippingRender() {
        PlatformAppDependency saved = new PlatformAppDependency();
        saved.setDepKey("db");
        saved.setType("EXTERNAL");
        saved.setExternalJson("{\"host\":\"live\"}");
        PlatformAppDependency changed = new PlatformAppDependency();
        changed.setDepKey("db");
        changed.setType("EXTERNAL");
        changed.setExternalJson("{\"host\":\"draft\"}");
        PlatformAppDependency missing = new PlatformAppDependency();
        missing.setDepKey("cache");
        missing.setType("MIDDLEWARE");
        missing.setInstanceId("redis");
        Map<String, Object> live = AppReleaseServiceTest.svc("old", "DB", "${db.host}", "URL", "${cache.url}");
        releases.selectByNo("prod", 11).setSnapshotJson(
                new AppSnapshot(Map.of("api", live), List.of(saved, missing)).toJson());
        when(deps.selectByApp("prod")).thenReturn(List.of(changed));
        when(gate.release(any(), any(), any(), any()))
                .thenReturn(new AppFeatureGate.Report(List.of("能力受限"), List.of("能力告警")));
        when(dependencyService.notReady(any())).thenReturn(List.of("实例未就绪"));
        when(dependencyService.degraded(any())).thenReturn(List.of("实例降级"));
        when(pipeline.problems(eq(target), any())).thenReturn(List.of("配置问题"));

        AppPromotionService.Preview preview = service.preview(request(null), "tenant");

        assertThat(preview.problems()).containsExactly("目标依赖 cache 已删除或换绑，请先发布目标配置",
                "能力受限", "实例未就绪", "配置问题");
        assertThat(preview.warnings()).startsWith("目标依赖 db 有未发布的连接配置，本次沿用目标线上连接",
                "能力告警", "实例降级");
        verify(pipeline, never()).validate(any(), any());
        verify(k8s, never()).render(any());
    }

    /** 计划已有问题时仍检查并发发布，不调用组件、依赖和试渲染。 */
    @Test void invalidPlanStillChecksActiveReleaseAndStopsBeforeTargetChecks() {
        source.setSnapshotJson(new AppSnapshot(Map.of("api", AppReleaseServiceTest.svc("old")), List.of()).toJson());

        assertThat(service.preview(request(null), "tenant").problems()).isNotEmpty();

        verify(executions).selectActiveByApp("prod");
        verify(gate, never()).release(any(), any(), any(), any());
        verify(dependencyService, never()).notReady(any());
        verify(pipeline, never()).problems(any(), any());
        verify(k8s, never()).render(any());
    }

    /** 只有 ERROR 阻断晋级，其他级别按返回顺序附加到告警。 */
    @Test void renderSeparatesBlockingErrorsFromOtherSeverities() {
        AppProblemDTO warning = new AppProblemDTO();
        warning.setSeverity("WARNING");
        warning.setMessage("渲染提示");
        AppProblemDTO unspecified = new AppProblemDTO();
        unspecified.setMessage("未指定级别");
        AppRenderResultDTO result = new AppRenderResultDTO();
        result.setProblems(List.of(warning, AppProblemDTO.error("api", "渲染错误"), unspecified));
        when(k8s.render(any())).thenReturn(result);

        AppPromotionService.Preview preview = service.preview(request(null), "tenant");

        assertThat(preview.problems()).containsExactly("渲染错误");
        assertThat(preview.warnings()).endsWith("渲染提示", "未指定级别");
    }
}

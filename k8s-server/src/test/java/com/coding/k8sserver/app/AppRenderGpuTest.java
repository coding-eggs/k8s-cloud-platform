package com.coding.k8sserver.app;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppNodeDTO;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.common.models.app.AppSpecDTO;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.View;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 验证应用渲染时 GPU 额度的请求范围、汇总范围及异常中止位置。 */
class AppRenderGpuTest {
    private static final Path CHART = Path.of("chart");
    private static final View APPROVED = new View("uid", 1, "EFFECTIVE", null, List.of(
            new Row("a100", GpuNamespaceQuota.RESOURCE_PREFIX + "a100", "DRA", 2L, 0L, 2L)));

    private final HelmRunner helm = mock(HelmRunner.class);
    private final ChartBundle charts = mock(ChartBundle.class);
    private final AppGpuRelease gpu = mock(AppGpuRelease.class);
    private final TenantSchedulingGuard scheduling = mock(TenantSchedulingGuard.class);
    private final AppRenderService renderer = new AppRenderService(helm, charts, null, gpu, scheduling);

    @BeforeEach
    void setUp() {
        when(charts.chartDir("app", "workload", "1.0.0")).thenReturn(CHART);
    }

    @Test
    void cpuOnlySkipsQuotaLookupAndAggregateCheck() {
        when(helm.renderLocal(eq(CHART), any(), eq("demo"))).thenReturn(deployment("api"));
        AppRenderResultDTO result = renderer.render(request(node("api", false)));
        assertThat(result.getProblems()).isEmpty();
        assertThat(result.getObjects()).hasSize(1);
        verifyNoInteractions(gpu);
    }

    @Test
    void sharesQuotaWithinOneRenderAndChecksOnlyNewDocuments() {
        // 同一命名空间的下一次渲染已没有生效额度，不能沿用上一请求的审批结果。
        View pending = new View("uid", 2, "PENDING", null, APPROVED.rows());
        when(gpu.quota("c1", "demo")).thenReturn(APPROVED, pending);
        HelmResult api = deployment("api");
        HelmResult first = deployment("first");
        HelmResult second = deployment("second");
        when(helm.renderLocal(eq(CHART), any(), eq("demo"))).thenReturn(api, first, second);
        AppRenderRequestDTO req = request(node("api", false), node("first", true), node("second", true));
        req.setRetainedNodes(Set.of("old"));
        req.setPreviousManifest(deployment("old").output());

        AppRenderResultDTO result = renderer.render(req);
        assertThat(result.getProblems()).isEmpty();
        assertThat(result.getObjects()).hasSize(4);
        verify(gpu).quota("c1", "demo");
        // 汇总时包括同批次的 CPU 节点，旧清单只在汇总完成后合并。
        String changed = String.join("\n---\n", api.output(), first.output(), second.output());
        verify(gpu).check("c1", "tenant", changed, APPROVED);

        AppRenderResultDTO retry = renderer.render(request(node("first", true), node("api", false)));
        assertThat(retry.getProblems()).containsExactly(AppProblemDTO.error(null, "目标命名空间 GPU 额度尚未生效：a100"));
        verify(gpu, times(2)).quota("c1", "demo");
        verify(helm, times(3)).renderLocal(eq(CHART), any(), eq("demo"));
        verifyNoMoreInteractions(gpu);
    }

    @Test
    void schedulingFailureStopsBeforeHelmAndSkipsAggregateCheck() {
        when(gpu.quota("c1", "demo")).thenReturn(APPROVED);
        doThrow(new CloudPlatformException(1005, "调度被拒绝"))
                .when(scheduling).validateApplication(eq("c1"), anyMap());
        AppRenderResultDTO result = renderer.render(request(node("first", true), node("next", false)));
        assertThat(result.getProblems()).containsExactly(AppProblemDTO.error(null, "调度被拒绝"));
        verify(gpu).quota("c1", "demo");
        verifyNoMoreInteractions(gpu);
        verifyNoInteractions(helm);
    }

    @Test
    void aggregateErrorFollowsNodeErrorsAndPrecedesInspectionAndRetentionErrors() {
        when(gpu.quota("c1", "demo")).thenReturn(APPROVED);
        String hook = """
                apiVersion: v1
                kind: ConfigMap
                metadata: {name: cfg, namespace: demo, annotations: {helm.sh/hook: pre-install}}
                """;
        when(helm.renderLocal(eq(CHART), any(), eq("demo")))
                .thenReturn(new HelmResult(false, 1, "模板错误"), new HelmResult(true, 0, hook));
        doThrow(new BusinessValidationException("额度不足")).when(gpu).check("c1", "tenant", hook, APPROVED);
        AppRenderRequestDTO req = request(node("first", true), node("second", true));
        req.setRetainedNodes(Set.of("old"));

        // 正式发布只取首个 ERROR。汇总抛错后仍检查前面已收集的文档及保留节点。
        AppRenderResultDTO result = renderer.render(req);
        assertThat(result.getManifest()).isEqualTo(hook);
        assertThat(result.getProblems()).containsExactly(
                AppProblemDTO.error("first", "渲染失败（退出码 1）"),
                AppProblemDTO.error(null, "额度不足"),
                AppProblemDTO.error(null, "ConfigMap/cfg：租户安装不允许 helm hook 资源"),
                AppProblemDTO.error(null, "线上清单缺少服务 old，请一并勾选后重新发布"));
    }

    private static HelmResult deployment(String key) {
        return new HelmResult(true, 0, """
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: %s, namespace: demo, labels: {platform.coding/app-node: %s}}
                """.formatted(key, key));
    }

    private static AppNodeDTO node(String key, boolean gpu) {
        AppNodeDTO node = new AppNodeDTO();
        node.setKey(key);
        node.setKind("SERVICE");
        node.setParams(gpu ? Map.of("image", "demo", "gpuSpecId", "a100", "gpuCards", 1) : Map.of("image", "demo"));
        return node;
    }

    private static AppRenderRequestDTO request(AppNodeDTO... nodes) {
        AppSpecDTO spec = new AppSpecDTO();
        spec.setNodes(List.of(nodes));
        AppRenderRequestDTO req = new AppRenderRequestDTO();
        req.setSpec(spec);
        req.setAppId("app");
        req.setAppSlug("demo");
        req.setClusterId("c1");
        req.setNamespace("demo");
        req.setContext(new AppExecutionContext("app", "tenant", "c1", "demo", "allocation", "uid"));
        return req;
    }
}

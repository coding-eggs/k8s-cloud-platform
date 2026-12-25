package com.coding.k8sserver.app;

import com.coding.common.models.app.AppNodeDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.common.models.app.AppSpecDTO;
import com.coding.k8sserver.chart.Violation;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证多份资源清单渲染时原始文档的保留。 */
class AppRenderServiceTest {

    /** 假 helm：不管 values，固定吐出 Deployment + Service，用来验证合并/去重/解析。 */
    private static HelmRunner fakeHelm(Path tempDir) {
        return new HelmRunner("true", List.of(), Map.of(), tempDir, Duration.ofSeconds(5)) {
            @Override
            public HelmResult renderLocal(Path chartDir, Path valuesFile, String namespace) {
                return new HelmResult(true, 0, """
                        apiVersion: apps/v1
                        kind: Deployment
                        metadata:
                          name: demo-web
                          namespace: %s
                        ---
                        apiVersion: v1
                        kind: Service
                        metadata:
                          name: demo-web
                          namespace: %s
                        """.formatted(namespace, namespace));
            }
        };
    }

    private static AppNodeDTO node(String key, String kind) {
        AppNodeDTO n = new AppNodeDTO();
        n.setKey(key);
        n.setKind(kind);
        n.setParams(Map.of("image", "nginx"));
        return n;
    }

    private static AppRenderRequestDTO request(AppNodeDTO... nodes) {
        AppSpecDTO spec = new AppSpecDTO();
        spec.setNamespace("demo");
        spec.setNodes(List.of(nodes));
        AppRenderRequestDTO req = new AppRenderRequestDTO();
        req.setClusterId("c1");
        req.setNamespace("demo");
        req.setAppId("app_1");
        req.setAppSlug("demo");
        req.setRevision(1);
        req.setSpec(spec);
        return req;
    }

    /** ChartBundle 会校验目录里有 Chart.yaml；测试里造一个最小 chart 目录即可。 */
    private static AppRenderService service(Path tempDir) throws IOException {
        Path chart = tempDir.resolve("app/workload/1.0.0/chart");
        Files.createDirectories(chart);
        Files.writeString(chart.resolve("Chart.yaml"), """
                apiVersion: v2
                name: app-workload
                version: 1.0.0
                """);
        TenantSchedulingGuard guard = Mockito.mock(TenantSchedulingGuard.class);
        return new AppRenderService(fakeHelm(tempDir), new ChartBundle(tempDir.toString()), null, null, guard);
    }

    @Test
    void retainsOriginalDocumentsAndRejectsMissingService(@TempDir Path tempDir) throws Exception {
        AppRenderRequestDTO request = request(node("web", "SERVICE"));
        request.setPreviousManifest("""
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: demo-api, namespace: demo, labels: {platform.coding/app-node: api}}
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata: {name: demo-api-env, namespace: demo, labels: {platform.coding/app-node: api}}
                """);
        request.setRetainedNodes(Set.of("api"));
        AppRenderService renderer = service(tempDir);
        AppRenderResultDTO result = renderer.render(request);
        assertThat(result.getProblems()).isEmpty();
        assertThat(result.getObjects()).filteredOn(o -> "api".equals(o.getRetainedNode())).hasSize(2);
        assertThat(result.getManifest()).contains("demo-api-env", "demo-web");
        request.setRetainedNodes(Set.of("missing"));
        assertThat(renderer.render(request).getProblems()).anyMatch(p -> p.getMessage().contains("missing"));
    }

    @Test
    void rendersAndListsObjects(@TempDir Path tempDir) throws Exception {
        AppRenderResultDTO r = service(tempDir).render(request(node("web", "SERVICE")));

        assertThat(r.getObjects()).extracting("kind").containsExactly("Deployment", "Service");
        assertThat(r.getObjects()).allSatisfy(o -> assertThat(o.getName()).isEqualTo("demo-web"));
        assertThat(r.getProblems()).isEmpty();
    }

    @Test
    void rejectsUnknownKindAsProblem(@TempDir Path tempDir) throws Exception {
        AppRenderResultDTO r = service(tempDir).render(request(node("job", "CRONJOB")));

        assertThat(r.getObjects()).isEmpty();
        assertThat(r.getProblems()).anySatisfy(p ->
                assertThat(p.getMessage()).contains("不支持的节点类型"));
    }

    @Test
    void reportsObjectNameConflictAcrossNodes(@TempDir Path tempDir) throws Exception {
        AppRenderResultDTO r = service(tempDir)
                .render(request(node("web", "SERVICE"), node("api", "SERVICE")));

        assertThat(r.getProblems()).anySatisfy(p -> assertThat(p.getMessage()).contains("对象名冲突"));
        // 冲突的第二份不进入清单（第一份保留）
        assertThat(r.getObjects()).hasSize(2);
    }

    @Test
    void mapsBlockingViolationToError() {
        assertThat(AppRenderService.problemFrom(new Violation(Violation.BLOCK, "HOST_PATH", "demo-web", "不允许"))
                .getSeverity()).isEqualTo("ERROR");
        assertThat(AppRenderService.problemFrom(new Violation(Violation.WARN, "HOOK", "demo-web", "提示"))
                .getSeverity()).isEqualTo("WARN");
    }
}

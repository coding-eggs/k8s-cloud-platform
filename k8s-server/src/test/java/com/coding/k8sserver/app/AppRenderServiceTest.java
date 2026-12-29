package com.coding.k8sserver.app;

import com.coding.common.models.app.AppInjectDTO;
import com.coding.common.models.app.AppNodeDTO;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.common.models.app.AppSpecDTO;
import com.coding.k8sserver.chart.Violation;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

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

    private static AppRenderService service(Path tempDir) throws IOException {
        return service(tempDir, fakeHelm(tempDir));
    }

    /** ChartBundle 会校验目录里有 Chart.yaml；测试里造一个最小 chart 目录即可。 */
    private static AppRenderService service(Path tempDir, HelmRunner helm) throws IOException {
        Path chart = tempDir.resolve("app/workload/1.0.0/chart");
        Files.createDirectories(chart);
        Files.writeString(chart.resolve("Chart.yaml"), """
                apiVersion: v2
                name: app-workload
                version: 1.0.0
                """);
        TenantSchedulingGuard guard = Mockito.mock(TenantSchedulingGuard.class);
        return new AppRenderService(helm, new ChartBundle(tempDir.toString()), null, null, guard);
    }

    private static HelmResult rendered(String yaml) {
        return new HelmResult(true, 0, yaml);
    }

    @Test
    void helmFailureContinuesWithSeparateValuesAndCleansEachFile(@TempDir Path tempDir) throws IOException {
        HelmRunner helm = Mockito.mock(HelmRunner.class);
        List<Path> files = new ArrayList<>();
        List<JsonNode> values = new ArrayList<>();
        YAMLMapper yaml = YAMLMapper.builder().build();
        when(helm.renderLocal(any(), any(), eq("demo"))).thenAnswer(call -> {
            // 下一节点启动时上一份文件应已删除，当前文件仍能被 Helm 读取。
            assertThat(files).allSatisfy(file -> assertThat(file).doesNotExist());
            Path file = call.getArgument(1);
            files.add(file);
            values.add(yaml.readTree(Files.readString(file)));
            return files.size() == 1 ? new HelmResult(false, 1, "模板出错")
                    : rendered("apiVersion: v1\nkind: ConfigMap\nmetadata: {name: jobs, namespace: demo}");
        });
        AppRenderRequestDTO req = request(node("web", "SERVICE"), node("jobs", "WORKER"));
        req.setRevision(null);
        req.setInjectByNode(Map.of("web", List.of(AppInjectDTO.value("COLOR", "blue"))));

        AppRenderResultDTO result = service(tempDir, helm).render(req);

        assertThat(result.getProblems()).containsExactly(AppProblemDTO.error("web", "渲染失败（退出码 1）"));
        assertThat(result.getObjects()).extracting(AppObjectRefDTO::getName).containsExactly("jobs");
        assertThat(files).hasSize(2).doesNotHaveDuplicates().allSatisfy(file -> assertThat(file).doesNotExist());
        assertThat(values.getFirst().at("/app/revision").asInt(-1)).isZero();
        assertThat(values.getFirst().at("/workload/env/0/value").asString()).isEqualTo("blue");
        assertThat(values.getLast().at("/workload/mode").asString()).isEqualTo("worker");
        assertThat(values.getLast().at("/workload/env").isEmpty()).isTrue();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void thrownFailureStopsNodesButStillInspectsEarlierOutputAndChecksRetention(@TempDir Path tempDir,
                                                                              CapturedOutput output)
            throws IOException {
        HelmRunner helm = Mockito.mock(HelmRunner.class);
        List<Path> files = new ArrayList<>();
        when(helm.renderLocal(any(), any(), eq("demo"))).thenAnswer(call -> {
            files.add(call.getArgument(1));
            if (files.size() == 1) {
                return rendered("apiVersion: v1\nkind: Namespace\nmetadata: {name: demo, namespace: demo}");
            }
            throw new IllegalStateException("private-render", new IOException("private-config"));
        });
        AppRenderRequestDTO req = request(node("first", "SERVICE"), node("fail", "WORKER"), node("last", "SERVICE"));
        req.setRetainedNodes(Set.of("old"));

        AppRenderResultDTO result = service(tempDir, helm).render(req);

        assertThat(files).hasSize(2).allSatisfy(file -> assertThat(file).doesNotExist());
        assertThat(result.getObjects()).extracting(AppObjectRefDTO::getKind).containsExactly("Namespace");
        // 正式发布使用首个 ERROR，静态检查和保留节点缺失的提示必须排在运行时异常之后。
        assertThat(result.getProblems()).containsExactly(
                AppProblemDTO.error(null, "应用渲染失败，请检查模板和集群配置"),
                AppProblemDTO.error(null, "Namespace/demo：应用不能创建命名空间"),
                AppProblemDTO.error(null, "线上清单缺少服务 old，请一并勾选后重新发布"));
        assertThat(output.getAll()).doesNotContain("private-");
    }

    @Test
    void invalidNamespacesDoNotReserveTheObjectName(@TempDir Path tempDir) throws IOException {
        String valid = "apiVersion: v1\nkind: Service\nmetadata: {name: web, namespace: demo}\n";
        HelmRunner helm = Mockito.mock(HelmRunner.class);
        when(helm.renderLocal(any(), any(), any())).thenReturn(rendered(
                "kind: Service\nmetadata: {name: web}\n---\n"
                + "kind: Service\nmetadata: {name: web, namespace: other}\n---\n" + valid));
        AppRenderResultDTO result = service(tempDir, helm).render(request(node("web", "SERVICE")));

        AppProblemDTO problem = AppProblemDTO.error("web", "渲染结果未声明目标命名空间 demo：Service/web");
        assertThat(result.getProblems()).containsExactly(problem, problem);
        assertThat(result.getManifest()).isEqualTo(valid);
        assertThat(result.getObjects()).extracting(AppObjectRefDTO::getNamespace).containsExactly("demo");
    }

    @Test
    void invalidDocumentsBlockPublishingWithoutExposingValues(@TempDir Path tempDir) throws IOException {
        // 无法解析和结构残缺的三个文档都要阻断发布，空文档、注释和有效资源可以共存。
        String valid = "apiVersion: v1\nkind: Service\nmetadata: {name: web, namespace: demo}\n";
        HelmRunner helm = Mockito.mock(HelmRunner.class);
        when(helm.renderLocal(any(), any(), any())).thenReturn(rendered(
                "# note\n---\n---\nprivate-value: [\n---\nmetadata: {name: a}\n---\nkind: Service\n---\n" + valid));
        AppRenderResultDTO result = service(tempDir, helm).render(request(node("web", "SERVICE")));

        assertThat(result.getProblems()).hasSize(3).allSatisfy(problem -> {
            assertThat(problem.getNodeKey()).isEqualTo("web");
            assertThat(problem.getSeverity()).isEqualTo("ERROR");
            assertThat(problem.getMessage()).doesNotContain("private-value", "metadata: {name: a}");
        });
        assertThat(result.getManifest()).isEqualTo(valid);
        assertThat(result.getObjects()).extracting(AppObjectRefDTO::getName).containsExactly("web");
    }

    /** 声称成功但没有任何资源时，已有发布不能被空节点覆盖。 */
    @Test
    void commentOnlyNodeBlocksRelease(@TempDir Path tempDir) throws IOException {
        HelmRunner helm = Mockito.mock(HelmRunner.class);
        when(helm.renderLocal(any(), any(), any())).thenReturn(rendered("# comment\n---\n  \n"));
        AppRenderResultDTO result = service(tempDir, helm).render(request(node("web", "SERVICE")));
        assertThat(result.getProblems()).extracting(AppProblemDTO::getSeverity).containsExactly("ERROR");
        assertThat(result.getObjects()).isEmpty();
    }

    @Test
    void retainedObjectsFollowNewOnesAndShareTheirConflictCheck(@TempDir Path tempDir) throws IOException {
        String fresh = "apiVersion: v1\nkind: Service\nmetadata: {name: web, namespace: demo}\n";
        String canary = """
                apiVersion: apps/v1
                kind: StatefulSet
                metadata:
                  name: 'api-canary'
                  namespace: demo
                  labels: {platform.coding/app-node: api-canary}
                  annotations: {helm.sh/hook: pre-install}
                """;
        String config = "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: api-env, namespace: demo,"
                + " labels: {platform.coding/app-node: api}}\n";
        AppRenderRequestDTO req = request(node("web", "SERVICE"));
        req.setRetainedNodes(new LinkedHashSet<>(List.of("api", "api-canary", "jobs")));
        req.setPreviousManifest("""
                kind: Service
                metadata: {name: web, namespace: demo, labels: {platform.coding/app-node: api}}
                ---
                kind: Deployment
                metadata: {name: api, namespace: other, labels: {platform.coding/app-node: api}}
                ---
                """ + canary + "\n---\n" + config);
        HelmRunner helm = Mockito.mock(HelmRunner.class);
        when(helm.renderLocal(any(), any(), any())).thenReturn(rendered(fresh));

        AppRenderResultDTO result = service(tempDir, helm).render(req);

        // 旧对象不参与新清单的 hook 检查。仅有 ConfigMap 不能证明 api 的工作负载已保留。
        AppProblemDTO invalid = AppProblemDTO.error("api", "服务 api 的线上对象无效或与本次发布重名");
        assertThat(result.getProblems()).containsExactly(invalid, invalid,
                AppProblemDTO.error(null, "线上清单缺少服务 api、jobs，请一并勾选后重新发布"));
        assertThat(result.getManifest()).isEqualTo(fresh + "\n---\n" + canary + "\n---\n" + config);
        assertThat(result.getObjects()).extracting(AppObjectRefDTO::getName, AppObjectRefDTO::getRetainedNode)
                .containsExactly(tuple("web", null), tuple("api-canary", "api-canary"), tuple("api-env", "api"));
    }

    @Test
    void missingLabelStopsRetentionBeforeLaterMatchingDocuments(@TempDir Path tempDir) throws IOException {
        AppRenderRequestDTO req = request();
        req.setRetainedNodes(Set.of("api"));
        req.setPreviousManifest("""
                kind: Service
                metadata: {name: other, namespace: demo}
                ---
                kind: Deployment
                metadata: {name: api, namespace: demo, labels: {platform.coding/app-node: api}}
                """);
        AppRenderResultDTO result = service(tempDir).render(req);

        assertThat(result.getObjects()).isEmpty();
        assertThat(result.getProblems()).containsExactly(
                AppProblemDTO.error(null, "线上对象缺少服务标签，无法安全地局部发布，请勾选全部服务"),
                AppProblemDTO.error(null, "线上清单缺少服务 api，请一并勾选后重新发布"));
    }

    @Test
    void malformedPreviousManifestBlocksPartialReleaseWithoutExposingConfiguration(@TempDir Path tempDir)
            throws IOException {
        AppRenderRequestDTO req = request();
        req.setRetainedNodes(Set.of("api"));
        req.setPreviousManifest("metadata: [ private-setting");
        AppRenderResultDTO result = service(tempDir).render(req);
        assertThat(result.getObjects()).isEmpty();
        assertThat(result.getProblems()).extracting(AppProblemDTO::getMessage)
                .anyMatch(message -> message.contains("线上清单无法解析"))
                .noneMatch(message -> message.contains("private-setting"));
    }

    @Test
    void incompleteRetainedWorkloadCannotStandInForARealService(@TempDir Path tempDir) throws IOException {
        AppRenderRequestDTO req = request();
        req.setRetainedNodes(Set.of("api"));
        req.setPreviousManifest("""
                apiVersion: apps/v1
                kind: Deployment
                metadata: {namespace: demo, labels: {platform.coding/app-node: api}}
                ---
                kind: Deployment
                metadata: {name: demo-api, namespace: demo, labels: {platform.coding/app-node: api}}
                """);
        AppRenderResultDTO result = service(tempDir).render(req);
        assertThat(result.getObjects()).isEmpty();
        assertThat(result.getProblems()).extracting(AppProblemDTO::getMessage)
                .anyMatch(message -> message.contains("线上清单缺少服务 api"));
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

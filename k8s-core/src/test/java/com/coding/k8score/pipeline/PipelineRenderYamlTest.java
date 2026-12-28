package com.coding.k8score.pipeline;

import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.k8score.pipeline.nodes.AllNodes;
import com.fasterxml.jackson.databind.JsonNode;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.tekton.v1.PipelineSpec;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** 从真实内置节点生成 YAML，检查普通任务和收尾任务的输出与挂载是否相互独立。 */
class PipelineRenderYamlTest {

    private final PipelineNodeRegistry registry = AllNodes.registry();
    private final PipelineCanvasOperations canvas =
            new PipelineCanvasOperations(registry, new PipelineRenderer(registry));

    @Test
    void onlyTheSelectedGitTaskUsesCredentialsAndThePinnedCommitButBothDeclareTheResult() throws IOException {
        String graph = """
                {"nodes":[
                  {"id":"docs","type":"git","config":{"repo":"https://git.example.org/docs.git","dir":"docs"}},
                  {"id":"app","type":"git","config":{"repo":"https://git.example.org/app.git","dir":"app",
                                                     "connectionId":"source"}}
                ]}""";
        String sha = "abc1234567890123456789012345678901234567";
        PipelineConnectionRef source = new PipelineConnectionRef("source", "https://git.example.org",
                "test-only-user", "test-only-marker");

        // 运行时只固定 app 的提交，连接内容也只能通过挂载文件提供给该节点。
        PipelineSpec spec = canvas.render(graph, Map.of("source", source), Map.of("app", sha));
        String yaml = Serialization.asYaml(spec);
        assertThat(yaml).doesNotContain("test-only-user", "test-only-marker");
        // 按 YAML 中的任务顺序核对，两条 Git 任务都应能归档提交信息。
        JsonNode tasks = Serialization.yamlMapper().readTree(yaml).required("tasks");
        assertThat(tasks).extracting(task -> task.path("name").asText()).containsExactly("docs", "app");
        for (JsonNode task : tasks) {
            JsonNode results = task.requiredAt("/taskSpec/results");
            assertThat(results.findValuesAsText("name")).containsExactly("git-commit");
            assertThat(results.findValuesAsText("type")).containsExactly("string");
            assertThat(task.at("/taskSpec/steps/0/env"))
                    .extracting(env -> env.path("name").asText(), env -> env.path("value").asText())
                    .contains(tuple("GIT_COMMIT_RESULT", "$(results.git-commit.path)"));
        }
        JsonNode docs = tasks.required(0);
        JsonNode app = tasks.required(1);
        assertThat(docs.path("workspaces").findValuesAsText("name")).containsExactly("ws");
        assertThat(docs.at("/taskSpec/steps/0/script").asText()).doesNotContain("/creds/", sha);
        assertThat(app.path("workspaces").findValuesAsText("name")).containsExactly("ws", "creds");
        assertThat(app.at("/taskSpec/steps/0/script").asText()).contains("/creds/git-credentials",
                "checkout --detach '" + sha + "'");
    }

    @Test
    void workspaceOrderFollowsTheCanvasEvenWhenTheFirstConsumerIsAFinallyTask() throws IOException {
        // 第一项是收尾任务，先声明 cache。按普通任务优先重新遍历会错误地让 creds 排在前面。
        String graph = """
                {"nodes":[
                  {"id":"cleanup","type":"shell","finallyTask":true,
                   "config":{"image":"alpine:3","command":"echo done","cache":"true"}},
                  {"id":"clone","type":"git","config":{"repo":"https://git.example.org/app.git","connectionId":"git"}},
                  {"id":"build","type":"shell","config":{"image":"alpine:3","command":"echo build","cache":"true"}},
                  {"id":"push","type":"image","finallyTask":true,"finallyWhen":"succeeded",
                   "config":{"registryConnectionId":"registry","imageName":"project/app"}}
                ],"edges":[{"from":"clone","to":"build"}]}""";
        Map<String, PipelineConnectionRef> connections = Map.of(
                "git", new PipelineConnectionRef("git", "https://git.example.org", null, null),
                "registry", new PipelineConnectionRef("registry", "registry.example.org", null, null));

        // 预览只提供连接地址，额外工作区仍按首次使用声明一次，普通与收尾任务分别保持画布顺序。
        String yaml = canvas.renderYaml(graph, connections);
        JsonNode spec = Serialization.yamlMapper().readTree(yaml);
        assertThat(spec.path("workspaces").findValuesAsText("name")).containsExactly("ws", "cache", "creds");
        JsonNode tasks = spec.required("tasks");
        JsonNode finallyTasks = spec.required("finally");
        assertThat(tasks).extracting(task -> task.path("name").asText()).containsExactly("clone", "build");
        assertThat(finallyTasks).extracting(task -> task.path("name").asText()).containsExactly("cleanup", "push");

        // Git 与镜像只挂凭据，两个 Shell 只挂缓存，Shell 均不声明任务输出。
        JsonNode build = tasks.required(1);
        JsonNode cleanup = finallyTasks.required(0);
        assertMounts(tasks.required(0), "creds");
        assertMounts(finallyTasks.required(1), "creds");
        assertMounts(build, "cache");
        assertMounts(cleanup, "cache");
        assertThat(build.required("taskSpec").has("results")).isFalse();
        assertThat(cleanup.required("taskSpec").has("results")).isFalse();
    }

    @Test
    void imageTasksShareOneTimestampAndPublishTheSameOrderedResultsInBothPhases() throws IOException {
        String graph = """
                {"nodes":[
                  {"id":"web","type":"image","config":{"registryConnectionId":"reg",
                    "imageName":"project/web","tagSource":"time"}},
                  {"id":"api","type":"image","finallyTask":true,"finallyWhen":"succeeded",
                   "config":{"registryConnectionId":"reg","imageName":"project/api","tagSource":"time"}}
                ]}""";
        PipelineConnectionRef connection = new PipelineConnectionRef("reg", "registry.example.org", null, null);

        // 同一份 YAML 中普通任务和收尾任务都应声明镜像地址和摘要，脚本写入相应的结果路径。
        String yaml = canvas.renderYaml(graph, Map.of("reg", connection));
        JsonNode spec = Serialization.yamlMapper().readTree(yaml);
        JsonNode web = spec.requiredAt("/tasks/0/taskSpec");
        JsonNode api = spec.requiredAt("/finally/0/taskSpec");
        for (JsonNode task : List.of(web, api)) {
            JsonNode results = task.required("results");
            assertThat(results.findValuesAsText("name")).containsExactly("image-ref", "image-digest");
            assertThat(results.findValuesAsText("type")).containsExactly("string", "string");
            // 两个路径都存在仍可能接反，需同时核对脚本变量和对应的结果名。
            assertThat(task.at("/steps/0/env"))
                    .extracting(env -> env.path("name").asText(), env -> env.path("value").asText())
                    .contains(tuple("IMAGE_REF_RESULT", "$(results.image-ref.path)"),
                            tuple("IMAGE_DIGEST_RESULT", "$(results.image-digest.path)"));
        }
        // 时间标签由本次渲染生成，只比较同一画布内的标签，避免依赖运行测试的时刻。
        String tag = web.at("/steps/0/script").asText().lines()
                .filter(line -> line.startsWith("TAG=")).findFirst().orElseThrow();
        assertThat(tag).matches("TAG='[0-9]{14}'");
        assertThat(api.at("/steps/0/script").asText().lines()).contains(tag);
    }

    /** 同名绑定和内联声明缺一不可，挂载点以节点脚本实际访问的路径为准。 */
    private static void assertMounts(JsonNode task, String extra) {
        JsonNode mounts = task.requiredAt("/taskSpec/workspaces");
        assertThat(mounts.findValuesAsText("name")).containsExactly("ws", extra);
        assertThat(mounts.findValuesAsText("mountPath")).containsExactly("/workspace", "/" + extra);
        assertThat(task.path("workspaces").findValuesAsText("name")).containsExactly("ws", extra);
    }
}

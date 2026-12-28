package com.coding.k8score.pipeline;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.k8score.pipeline.PipelineCanvas.CanvasEdge;
import com.coding.k8score.pipeline.PipelineCanvas.CanvasNode;
import com.coding.k8score.pipeline.nodes.GitCloneNode;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.tekton.v1.PipelineSpec;
import io.fabric8.tekton.v1.PipelineTask;
import io.fabric8.tekton.v1.Step;
import io.fabric8.tekton.v1.WhenExpression;
import io.fabric8.tekton.v1.WorkspaceDeclaration;
import io.fabric8.tekton.v1.WorkspacePipelineTaskBinding;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证从整张画布生成流水线定义。 */
class PipelineRendererTest {

    // Git 使用真实节点，连同脚本写出的提交结果一起校验。
    private final PipelineNodeRegistry registry =
            new PipelineNodeRegistry(List.of(new GitCloneNode(), new EchoNode()));
    private final PipelineRenderer renderer = new PipelineRenderer(registry);

    /** 用于检查流水线渲染结果的测试节点。 */
    static class EchoNode implements PipelineNode {
        @Override public String type() { return "echo"; }
        @Override public NodeSchema formSchema() { return new NodeSchema(List.of(NodeField.text("msg", "消息", false))); }
        @Override public RenderedStep render(NodeContext ctx) {
            return new RenderedStep(List.of(newStep("echo-" + ctx.nodeName())));
        }
    }

    /** 把"这次渲染给我的时刻"记下来 —— 用来钉住「整张画布只取一次时刻」。 */
    static class ClockNode implements PipelineNode {
        final List<LocalDateTime> seen = new ArrayList<>();
        @Override public String type() { return "clock"; }
        @Override public NodeSchema formSchema() { return new NodeSchema(List.of(NodeField.text("x", "x", false))); }
        @Override public RenderedStep render(NodeContext ctx) {
            // ⚠️ 这个 sleep 是**测试能成立的前提**，不是随手加的：Windows 上 `LocalDateTime.now()`
            //    是**毫秒**粒度，两次紧挨着的调用会落在同一毫秒里、比出来相等 ——
            //    那样"整张画布只取一次时刻"这条断言就成了摆设（第一版正是如此，
            //    变异成"每个节点各取一次 now()"之后测试照样绿，被变异测试戳穿了）。
            //    睡过时钟粒度之后，"各取一次"才会真的差开，这条断言才算数。
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            seen.add(ctx.renderedAt());
            return new RenderedStep(List.of(newStep("clock-" + ctx.nodeName())));
        }
    }

    @Test
    void theWholeCanvasIsRenderedWithOneSingleInstant() {
        // ⭐ 一张画布上两个镜像节点（web + auth）必须拿到**同一个** tag ——
        //    那正是"同一次运行的产物配套"的意思。渲染器若给每个节点各取一次 now()，
        //    两个 tag 就会差几百微秒、彻底对不上。（时间戳当 tag 是新功能，这条是它的地基。）
        ClockNode clock = new ClockNode();
        PipelineRenderer r = new PipelineRenderer(new PipelineNodeRegistry(List.of(clock)));

        r.render(canvas(List.of(node("n1", "clock"), node("n2", "clock")), List.of()), "ws");

        assertThat(clock.seen).hasSize(2).doesNotContainNull();
        assertThat(clock.seen.get(0)).isEqualTo(clock.seen.get(1));
    }
    private static Step newStep(String name) {
        Step s = new Step();
        s.setName(name);
        s.setImage("alpine:3");
        return s;
    }

    private static PipelineCanvas canvas(List<CanvasNode> nodes, List<CanvasEdge> edges) {
        return new PipelineCanvas(nodes, edges);
    }

    private static CanvasNode node(String id, String type) {
        return new CanvasNode(id, type, null, Map.of("repo", "x", "msg", "y"));
    }

    /** 起了显示名的节点（名字只给人看，不进 task 名） */
    private static CanvasNode named(String id, String type, String name) {
        return new CanvasNode(id, type, name, Map.of("repo", "x", "msg", "y"));
    }

    @Test
    void aSingleNodeBecomesOnePipelineTask() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git")), List.of()), "ws");

        assertThat(spec.getTasks()).hasSize(1);
        assertThat(spec.getTasks().get(0).getName()).isEqualTo("n1");
        assertThat(spec.getTasks().getFirst().getTaskSpec().getResults()).singleElement()
                .satisfies(result -> assertThat(result.getName()).isEqualTo("git-commit"));
    }

    @Test
    void taskResultsFollowTheRegisteredNodeEvenUnderADifferentType() {
        // 仅在测试目录中换一个类型编码，克隆脚本仍要写出同一个提交结果。
        PipelineNode source = new GitCloneNode() {
            @Override
            public String type() {
                return "source";
            }
        };
        PipelineRenderer custom = new PipelineRenderer(new PipelineNodeRegistry(List.of(source)));
        PipelineSpec spec = custom.render(canvas(List.of(node("checkout", "source")), List.of()), "ws");

        assertThat(task(spec, "checkout").getTaskSpec().getResults()).singleElement()
                .satisfies(result -> assertThat(result.getName()).isEqualTo("git-commit"));
    }

    @Test
    void anEdgeBecomesRunAfter() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"), node("n2", "echo")),
                        List.of(new CanvasEdge("n1", "n2"))), "ws");

        PipelineTask second = spec.getTasks().stream()
                .filter(t -> t.getName().equals("n2")).findFirst().orElseThrow();
        assertThat(second.getRunAfter()).containsExactly("n1");
    }

    @Test
    void unconnectedNodesAreConcurrentNotBroken() {
        // 没有连线 = 并发，这是 Tekton 的默认语义。**不能被当成"没连上"而拒掉** ——
        // UI 上要给这个语义提示，渲染器则必须原样产出一个不带 runAfter 的 task
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"), node("n2", "echo")), List.of()), "ws");

        assertThat(spec.getTasks()).hasSize(2);
        assertThat(spec.getTasks()).allSatisfy(t -> assertThat(t.getRunAfter()).isNullOrEmpty());
    }

    @Test
    void forkThenJoinKeepsBothEdges() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("a", "git"), node("b", "echo"), node("c", "echo"), node("d", "echo")),
                        List.of(new CanvasEdge("a", "b"),
                                new CanvasEdge("a", "c"),
                                new CanvasEdge("b", "d"),
                                new CanvasEdge("c", "d"))), "ws");

        PipelineTask d = spec.getTasks().stream().filter(t -> t.getName().equals("d")).findFirst().orElseThrow();
        assertThat(d.getRunAfter()).containsExactlyInAnyOrder("b", "c");
    }

    /** 任务名与运行前的裁剪使用同一规则，显示名仍允许中文。 */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "UPPER", "a.b", "a_b", "-a", "a-", "a b", "中文",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    void rejectsInvalidTaskIdsBeforeRendering(String id) {
        assertInvalid(canvas(List.of(named(id, "echo", "编译")), List.of()), "节点 id");
    }

    @Test
    void acceptsBoundaryTaskNamesWithoutChangingTheDisplayName() {
        String id = "9" + "a".repeat(60) + "-b";
        PipelineSpec spec = renderer.render(canvas(List.of(named(id, "echo", "编译")), List.of()), "ws");
        assertThat(task(spec, id).getDisplayName()).isEqualTo("编译");
    }

    @Test
    void aCycleIsRejectedNotRendered() {
        // ⭐ Review Focus #1：连成 A→B→A。绝不能让一个环走到集群去
        assertThatThrownBy(() -> renderer.render(
                canvas(List.of(node("a", "git"), node("b", "echo")),
                        List.of(new CanvasEdge("a", "b"),
                                new CanvasEdge("b", "a"))), "ws"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("环");
    }

    @Test
    void selfLoopIsAlsoACycle() {
        assertThatThrownBy(() -> renderer.render(
                canvas(List.of(node("a", "git")),
                        List.of(new CanvasEdge("a", "a"))), "ws"))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void anEdgePointingAtAnUnknownNodeIsRejected() {
        assertThatThrownBy(() -> renderer.render(
                canvas(List.of(node("a", "git")),
                        List.of(new CanvasEdge("a", "ghost"))), "ws"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("ghost");
    }

    @Test
    void anEmptyCanvasIsRejected() {
        assertThatThrownBy(() -> renderer.render(canvas(List.of(), List.of()), "ws"))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void duplicateIdTakesPrecedenceOverBrokenEdgesAndUnsupportedNodeTypes() {
        PipelineCanvas invalid = canvas(List.of(node("same", "unknown"), node("same", "echo")),
                List.of(new CanvasEdge("missing", "same")));
        assertInvalid(invalid, "节点 id 重复：same");
    }

    @Test
    void missingSourceIsReportedBeforeMissingDestinationOrNodeConfiguration() {
        PipelineCanvas invalid = canvas(List.of(withRun("a", "echo", "bad", false, null)),
                List.of(new CanvasEdge("source", "target")));
        assertInvalid(invalid, "连线指向了不存在的节点：source");
    }

    @Test
    void anOutgoingEdgeFromAFinallyTaskFailsBeforeTheAllFinallyCheck() {
        // 两端都是收尾节点时，提示起点。校验连线发生在检查普通任务数量之前。
        CanvasNode cleanup = withRun("cleanup", "echo", null, true, null);
        CanvasNode notify = withRun("notify", "echo", null, true, null);
        assertInvalid(canvas(List.of(cleanup, notify), List.of(new CanvasEdge("cleanup", "notify"))),
                "收尾执行的节点不参与顺序，不能连线：cleanup");
        assertInvalid(canvas(List.of(cleanup, node("build", "echo")), List.of(new CanvasEdge("cleanup", "build"))),
                "收尾执行的节点不参与顺序，不能连线：cleanup");
    }

    @Test
    void reportsTheCycleWithoutTheLeadingNodeBeforeRendering() {
        // 环实际在 b 和 c 之间，即使从 a 进入也只能报告闭环的路径。
        PipelineCanvas invalid = canvas(List.of(node("a", "unknown"), node("b", "echo"), node("c", "echo")),
                List.of(new CanvasEdge("a", "b"), new CanvasEdge("b", "c"), new CanvasEdge("c", "b")));
        assertInvalid(invalid, "b → c → b");
        PipelineCanvas disconnected = canvas(List.of(node("alone", "echo"), node("c", "echo"),
                node("a", "echo"), node("b", "echo")), invalid.edges());
        assertInvalid(disconnected, "c → b → c");
        assertInvalid(canvas(List.of(node("x", "echo")), List.of(new CanvasEdge("x", "x"))), "x → x");
    }

    /** 很长的前置路径不应消耗方法调用栈，提示仍然只显示实际闭环。 */
    @Test
    void longPathBeforeCycleStillReturnsTheCorrectValidationError() {
        List<CanvasNode> nodes = new ArrayList<>();
        List<CanvasEdge> edges = new ArrayList<>();
        String previous = "start";
        nodes.add(node(previous, "echo"));
        for (int i = 0; i < 10000; i++) {
            String id = "n" + i;
            nodes.add(node(id, "echo"));
            edges.add(new CanvasEdge(previous, id));
            previous = id;
        }
        edges.add(new CanvasEdge(previous, "n9998"));
        assertInvalid(canvas(nodes, edges), "n9998 → n9999 → n9998");
    }

    @Test
    void dependencyOrderFollowsFirstEdgeAndDoesNotReorderTasks() {
        // 下游排在画布最前，连线顺序与节点顺序相反，重复连线只生成一条依赖。
        PipelineCanvas input = canvas(List.of(node("join", "echo"), node("a", "echo"), node("b", "echo")),
                List.of(new CanvasEdge("b", "join"), new CanvasEdge("a", "join"), new CanvasEdge("b", "join")));
        PipelineSpec spec = renderer.render(input, "ws");

        assertThat(spec.getTasks()).extracting(PipelineTask::getName).containsExactly("join", "a", "b");
        assertThat(task(spec, "join").getRunAfter()).containsExactly("b", "a");
    }

    @Test
    void ordinaryTasksIgnoreFinallyTimingAndBlankFailurePolicyOnLegacyCanvases() {
        // 老画布可以没有 edges 和 finallyTask。普通任务不解析收尾时机。
        CanvasNode build = withRun("build", "echo", "  ", null, "ignored");
        PipelineSpec spec = renderer.render(canvas(List.of(build), null), "ws", Map.of(), null);
        PipelineTask task = task(spec, "build");
        assertThat(task.getOnError()).isNull();
        assertThat(task.getRunAfter()).isNullOrEmpty();
        assertThat(task.getWhen()).isNullOrEmpty();
        assertThat(spec.getFinally()).isNullOrEmpty();
    }

    @Test
    void onErrorIsCheckedBeforeFinallyTimingAndBeforeTheNextNode() {
        CanvasNode cleanup = withRun("cleanup", "echo", "bad", true, "bad-timing");
        assertInvalid(canvas(List.of(cleanup, node("next", "unknown")), List.of()),
                "节点 cleanup 的失败处理认不出来：bad");
    }

    /** 校验阶段决定用户先看到哪一处错误，同时保持原有业务响应码。 */
    private void assertInvalid(PipelineCanvas canvas, String detail) {
        assertThatThrownBy(() -> renderer.render(canvas, "ws"))
                .isInstanceOfSatisfying(CloudPlatformException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(EnumResponseType.PIPELINE_INVALID.getCode());
                    assertThat(failure.getMsg()).contains(detail);
                });
    }

    @Test
    void aNodeNameBecomesTheDisplayNameNotTheTaskName() {
        // ⭐ 名字是**给人看**的（可以中文），id 才是 Tekton 的 task 名：
        // 日志、运行状态、历史键（stepsJson）全按 id 走，所以起个名字不动任何契约
        PipelineSpec spec = renderer.render(
                canvas(List.of(named("git-l8x31", "git", "拉取代码")), List.of()), "ws");

        PipelineTask task = spec.getTasks().get(0);
        assertThat(task.getName()).isEqualTo("git-l8x31");
        assertThat(task.getDisplayName()).isEqualTo("拉取代码");
    }

    @Test
    void aNodeWithoutANameGetsNoDisplayName() {
        // 没起名 = 不写 displayName（而不是写个空串），这样渲染结果和这一版之前一模一样
        PipelineSpec spec = renderer.render(canvas(List.of(node("n1", "git")), List.of()), "ws");

        assertThat(spec.getTasks().get(0).getDisplayName()).isNull();
    }

    @Test
    void aWhitespaceOnlyNameCountsAsUnnamed() {
        PipelineSpec spec = renderer.render(canvas(List.of(named("n1", "git", "   ")), List.of()), "ws");

        assertThat(spec.getTasks().get(0).getDisplayName()).isNull();
    }

    @Test
    void everyNodeGetsTheSharedWorkspaceWithoutTheUserKnowing() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"), node("n2", "echo")), List.of()), "ws");

        assertThat(spec.getWorkspaces()).extracting(w -> w.getName()).containsExactly("ws");
    }

    @Test
    void renderingIsDeterministic() {
        // 此画布没有使用时间戳标签，两次独立渲染应得到相同的任务配置。
        PipelineCanvas c = canvas(List.of(node("n1", "git"), node("n2", "echo")), List.of());
        assertThat(renderer.render(c, "ws")).isEqualTo(renderer.render(c, "ws"));
    }

    // ==================== 运行控制：失败也继续 / 收尾执行 ====================
    //
    // ⚠️ 这两个开关为什么**只**做到这一步（2026-10-16 用 --dry-run=server 实测过）：
    //   · `tasks[]` 里的 `when` **不能引用任何任务的执行状态** —— webhook 直接拒：
    //       invalid value: pipeline tasks can not refer to execution status of any other
    //       pipeline task or aggregate status of tasks
    //     所以「上游失败才走这条线」「上游成功才走这条线」**在 tasks[] 里表达不出来**。
    //     （顺带：上游失败本来就会跳过所有下游，所以「成功才继续」是 Tekton 的默认行为，不用开关。）
    //   · 执行状态条件**只有 finally 能用**（`$(tasks.status)` / `$(tasks.X.status)`）。
    //   · finally **没有 runAfter、也不按顺序跑** —— 它们同时开跑。
    // 于是「失败成功如何走」在这套画布上的落点就是下面这两个字段。

    @Test
    void aNodeThatContinuesOnErrorRendersOnErrorContinue() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"), withRun("n2", "echo", PipelineRenderer.CONTINUE, null, null)),
                        List.of(new CanvasEdge("n1", "n2"))), "ws");

        PipelineTask second = task(spec, "n2");
        assertThat(second.getOnError()).isEqualTo("continue");
        assertThat(second.getRunAfter()).containsExactly("n1");   // 开关不动连线语义
    }

    @Test
    void anUnknownOnErrorIsRejected() {
        // 同理：存下来的画布是外部输入，认不出来的失败处理不能**静默丢掉**（那等于开关没生效）
        assertThatThrownBy(() -> renderer.render(
                canvas(List.of(withRun("n1", "git", "explode", null, null)), List.of()), "ws"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("失败处理")
                .hasMessageContaining("n1");
    }

    @Test
    void aNodeWithoutRunControlRendersNeitherOnErrorNorFinally() {
        // 没勾任何开关 → 一个字段都不多写（老画布渲染出来与加这个功能之前逐字节一致）
        PipelineSpec spec = renderer.render(canvas(List.of(node("n1", "git")), List.of()), "ws");

        assertThat(spec.getTasks().get(0).getOnError()).isNull();
        assertThat(spec.getFinally()).isNullOrEmpty();
    }

    @Test
    void withoutFinallyNodesTheRenderedYamlHasNoFinallySection() {
        // 普通流水线的 YAML 里不该冒出一个空的 `finally:`（老运行的 YAML 还要能对着看）
        String yaml = Serialization.asYaml(
                renderer.render(canvas(List.of(node("n1", "git")), List.of()), "ws"));

        assertThat(yaml).doesNotContain("finally");
    }

    @Test
    void aFinallyNodeLandsInTheFinallyListNotInTasks() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"), withRun("n9", "echo", null, true, null)), List.of()), "ws");

        assertThat(spec.getTasks()).extracting(PipelineTask::getName).containsExactly("n1");
        assertThat(spec.getFinally()).extracting(PipelineTask::getName).containsExactly("n9");
    }

    @Test
    void finallyRunsAlwaysWhenNoTimingIsChosen() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"), withRun("n9", "echo", null, true, null)), List.of()), "ws");

        assertThat(finallyTask(spec, "n9").getWhen()).isNullOrEmpty();
    }

    @Test
    void finallyOnFailureAsksForAnythingButSuccess() {
        // ⚠️ 有意**不**写 values: ["Failed"]：聚合值的档位是 Succeeded / Completed / Failed / None，
        //    而 Completed 那一档的含义是「有任务被跳过」—— 平台上唯一能造成跳过的原因就是上游失败，
        //    所以「只要不是全成功、也不是全跳过」才是「前面失败了」的准确表达（两种档位口径下都成立）。
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"),
                        withRun("n9", "echo", null, true, PipelineRenderer.WHEN_FAILED)), List.of()), "ws");

        WhenExpression when = onlyWhen(spec, "n9");
        assertThat(when.getInput()).isEqualTo("$(tasks.status)");
        assertThat(when.getOperator()).isEqualTo("notin");
        assertThat(when.getValues()).containsExactly("Succeeded", "None");
    }

    @Test
    void finallyOnSuccessRunsOnlyWhenEverythingSucceeded() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"),
                        withRun("n9", "echo", null, true, PipelineRenderer.WHEN_SUCCEEDED)), List.of()), "ws");

        WhenExpression when = onlyWhen(spec, "n9");
        assertThat(when.getInput()).isEqualTo("$(tasks.status)");
        assertThat(when.getOperator()).isEqualTo("in");
        assertThat(when.getValues()).containsExactly("Succeeded");
    }

    @Test
    void anUnknownFinallyTimingIsRejected() {
        // 存下来的画布是**外部输入**（前端可以绕过），未知取值不能静默当成"总是执行"
        assertThatThrownBy(() -> renderer.render(
                canvas(List.of(node("n1", "git"), withRun("n9", "echo", null, true, "什么时候都行")), List.of()),
                "ws"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("收尾时机");
    }

    @Test
    void aFinallyNodeKeepsTheSharedWorkspaceBound() {
        // 收尾节点走的是同一条构造路径 —— 少一个 workspace 绑定就整个 TaskRun 起不来
        // （declared workspace "ws" is required but has not been bound）
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"), withRun("n9", "echo", null, true, null)), List.of()), "ws");

        PipelineTask n9 = finallyTask(spec, "n9");
        assertThat(n9.getTaskSpec().getWorkspaces())
                .extracting(WorkspaceDeclaration::getName).containsExactly("ws");
        assertThat(n9.getWorkspaces())
                .extracting(WorkspacePipelineTaskBinding::getName).containsExactly("ws");
    }

    @Test
    void aFinallyNodeCanAlsoContinueOnError() {
        PipelineSpec spec = renderer.render(
                canvas(List.of(node("n1", "git"),
                        withRun("n9", "echo", PipelineRenderer.CONTINUE, true, PipelineRenderer.WHEN_FAILED)),
                        List.of()), "ws");

        PipelineTask n9 = finallyTask(spec, "n9");
        assertThat(n9.getOnError()).isEqualTo("continue");
        assertThat(n9.getWhen()).hasSize(1);
    }

    @Test
    void anEdgeTouchingAFinallyNodeIsRejected() {
        // 收尾节点**不参与顺序**（Tekton 里它们没有 runAfter、且同时开跑）。
        // 画布上还连着一根线 = 画布在说谎，必须拒掉而不是静默丢掉那根线
        assertThatThrownBy(() -> renderer.render(
                canvas(List.of(node("n1", "git"), withRun("n9", "echo", null, true, null)),
                        List.of(new CanvasEdge("n1", "n9"))), "ws"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("收尾")
                .hasMessageContaining("n9");
    }

    @Test
    void aCanvasMadeOnlyOfFinallyNodesIsRejected() {
        // 全是 finally = tasks 为空 —— Tekton 那边也起不来，报错要报在我们自己嘴里
        assertThatThrownBy(() -> renderer.render(
                canvas(List.of(withRun("n1", "git", null, true, null)), List.of()), "ws"))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("收尾");
    }

    /** 收尾节点（finally）—— 时机见 {@link PipelineRenderer#WHEN_FAILED} 那几个常量 */
    private static CanvasNode withRun(String id, String type, String onError,
                                      Boolean finallyTask, String finallyWhen) {
        return new CanvasNode(id, type, null, Map.of("repo", "x", "msg", "y"),
                null, onError, finallyTask, finallyWhen);
    }

    private static PipelineTask task(PipelineSpec spec, String name) {
        return spec.getTasks().stream().filter(t -> name.equals(t.getName())).findFirst().orElseThrow();
    }

    private static PipelineTask finallyTask(PipelineSpec spec, String name) {
        return spec.getFinally().stream().filter(t -> name.equals(t.getName())).findFirst().orElseThrow();
    }

    private static WhenExpression onlyWhen(PipelineSpec spec, String name) {
        return finallyTask(spec, name).getWhen().get(0);
    }
}

package com.coding.k8score.pipeline;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.models.pipeline.PipelineNodeId;
import com.coding.k8score.pipeline.PipelineCanvas.CanvasEdge;
import com.coding.k8score.pipeline.PipelineCanvas.CanvasNode;
import com.coding.k8score.pipeline.RenderedStep.WorkspaceRef;
import io.fabric8.tekton.v1.EmbeddedTask;
import io.fabric8.tekton.v1.PipelineSpec;
import io.fabric8.tekton.v1.PipelineTask;
import io.fabric8.tekton.v1.PipelineWorkspaceDeclaration;
import io.fabric8.tekton.v1.WorkspaceDeclaration;
import io.fabric8.tekton.v1.WorkspacePipelineTaskBinding;
import io.fabric8.tekton.v1.WhenExpression;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 将画布渲染为 Tekton {@code PipelineSpec}，不读写集群资源。
 *
 * <p>三条硬规则（spec §3.1）：
 * <ol>
 *   <li><b>有向无环</b> —— 有环直接拒，绝不让它走到集群；</li>
 *   <li><b>连线 → {@code runAfter}</b>；</li>
 *   <li><b>没有连线 = 并发</b>（Tekton 的默认语义）—— <b>不是错误</b>，UI 要给提示。</li>
 * </ol>
 *
 * <p>⚠️ <b>每条 task 的 {@code taskSpec} 全部内联</b>（台账 S3.5.3 已定）——
 * 消掉跨命名空间引用与 ClusterTask 废弃那一堆问题。
 *
 * <p>节点实现从 {@link PipelineNodeRegistry} 获取。同一次渲染内各节点共用一个时刻，
 * 使用时间戳标签的镜像节点在不同次渲染时可能产生不同的标签。
 */

@Component
public final class PipelineRenderer {

    /** 挂凭据的 workspace：Git 和镜像任务使用统一的挂载点，各自选择所需子目录。 */
    public static final String CREDS_WORKSPACE = "creds";
    public static final String CREDS_MOUNT = "/creds";

    /**
     * 隐式共享 workspace 的挂载点。**必须显式声明**（见 {@link #declaration} 的调用点）。
     *
     * <p>⚠️ Tekton 对**没写 {@code mountPath}** 的 workspace 默认挂到 {@code /workspace/<workspace 名>}
     * （{@code pkg/pod/pod.go} 里 {@code filepath.Join(workspaceDir, ws.Name)}），而 {@code /workspace}
     * 本身站的是 Tekton 自己的空目录（{@code tekton-internal-workspace}）。真撞到过（2026-10-15）：
     * git 节点写的东西全落进那个空目录、**根本没进 PVC** —— 名为"共享 workspace"，
     * 实际下游一个字节都看不到，且 {@code git clone} 会因为目录非空直接失败。
     */
    public static final String WORKSPACE_MOUNT = "/workspace";

    /**
     * 依赖缓存的 workspace：名字与挂载点与节点的缓存环境变量成对（见 {@code CacheEnv}）。
     *
     * <p>⚠️ 它与 {@code creds} 的区别是**卷的来源**：creds 绑的是每次运行现建的 Secret，
     * 而 cache 绑的是一块**跨运行保留**的 PVC（平台按 集群+命名空间 建一块，跑完不删）——
     * 所以「每次重下 jar」才有解（2026-10-15 定的方案）。
     */
    public static final String CACHE_WORKSPACE = "cache";
    public static final String CACHE_MOUNT = "/cache";

    /**
     * 「失败也继续」的取值 —— Tekton 的 {@code task.onError} 目前**只有这一个合法值**，
     * 所以画布上它是个开关，落到 YAML 里是这个字符串（原样透传，不做映射表）。
     */
    public static final String CONTINUE = "continue";

    /**
     * 收尾节点的执行时机（画布上的三选一）。
     *
     * <p>⚠️ 这三个字符串**前端也写着一份**（{@code NodePropsPanel.vue} 的「运行控制」段）——
     * 改这里要同时改那边。
     */
    public static final String WHEN_ALWAYS = "always";
    public static final String WHEN_FAILED = "failed";
    public static final String WHEN_SUCCEEDED = "succeeded";

    /**
     * 聚合状态变量。**只能用在 {@code finally} 里** —— 写在 {@code tasks[]} 的 {@code when} 上，
     * 校验 webhook 会直接拒（见下面 {@link #finallyWhenOf} 的说明）。
     */
    public static final String AGGREGATE_STATUS = "$(tasks.status)";

    private final PipelineNodeRegistry nodes;

    public PipelineRenderer(PipelineNodeRegistry nodes) {
        this.nodes = nodes;
    }

    /**
     * 渲染不依赖连接和固定提交的画布。
     *
     * @param canvas 流水线画布
     * @param workspaceClaimName 所有任务共享的工作区名称
     * @return 内联任务的流水线规格
     * @throws CloudPlatformException 画布或节点配置无效
     */
    public PipelineSpec render(PipelineCanvas canvas, String workspaceClaimName) {
        return render(canvas, workspaceClaimName, Map.of());
    }

    /**
     * 使用连接信息渲染画布，不固定 Git 提交。
     *
     * @param canvas 流水线画布
     * @param workspaceClaimName 所有任务共享的工作区名称
     * @param connections 按 ID 索引的可用连接，预览和保存校验只提供地址等非敏感信息
     * @return 内联任务的流水线规格
     * @throws CloudPlatformException 画布或节点配置无效
     */
    public PipelineSpec render(PipelineCanvas canvas, String workspaceClaimName,
                               Map<String, PipelineConnectionRef> connections) {
        return render(canvas, workspaceClaimName, connections, Map.of());
    }

    /**
     * 校验画布，按画布顺序渲染普通任务和收尾任务。依赖只决定执行顺序。
     *
     * @param canvas 流水线画布
     * @param workspaceClaimName 所有任务共享的工作区名称，具体 PVC 由创建运行的流程绑定
     * @param connections 按 ID 索引的可用连接，凭据内容不写入渲染结果
     * @param pins 按节点 ID 指定本次运行的 Git 提交，未提供时沿用节点的分支配置
     * @return 包含任务、执行条件和工作区声明的流水线规格
     * @throws CloudPlatformException 画布、节点配置或运行策略无效
     */
    public PipelineSpec render(PipelineCanvas canvas, String workspaceClaimName,
                               Map<String, PipelineConnectionRef> connections,
                               Map<String, String> pins) {
        // 先拒绝空画布和重复 ID，再按节点 ID 检查连线的两端。
        Map<String, CanvasNode> byId = validateNodes(canvas);
        List<CanvasEdge> edges = canvas.edges() == null ? List.of() : canvas.edges();
        // 普通任务按连线汇总前置任务，收尾任务不允许参与连线。
        Map<String, Set<String>> runAfter = resolveDependencies(byId, edges);
        // 保留画布的搜索顺序，先报告环路，再检查是否缺少普通任务。
        rejectCycles(byId.keySet(), edges);
        // 全部为收尾节点时无法生成有效的 tasks 列表。
        validateFinallyNodes(canvas.nodes());

        List<PipelineTask> tasks = new ArrayList<>();
        List<PipelineTask> finallyTasks = new ArrayList<>();
        Set<String> extraWorkspaces = new LinkedHashSet<>();
        // 一张画布共用一个时刻，避免多个镜像节点跨秒生成不同的时间戳标签。
        LocalDateTime renderedAt = LocalDateTime.now();
        Map<String, String> sourcePins = pins == null ? Map.of() : pins;
        for (CanvasNode node : canvas.nodes()) {
            // 按画布顺序选取实现，前一节点的渲染或运行策略错误优先于后续节点的类型错误。
            PipelineNode implementation = nodes.of(node.type());
            // 节点 ID 同时作为任务名和固定提交的查询键，用户填写的显示名只用于展示。
            NodeContext context = new NodeContext(node.id(), node.id(), workspaceClaimName, node,
                    connections, renderedAt, sourcePins);
            // 节点自己生成执行脚本、额外挂载需求和输出声明。
            RenderedStep rendered = implementation.render(context);
            // 任务直接内联步骤及结果，保留没有输出的节点原有的 YAML 结构。
            PipelineTask task = renderTask(node, rendered);
            // 两类任务共用挂载规则，流水线级工作区按首次出现顺序声明。
            bindTaskWorkspaces(task, workspaceClaimName, rendered.workspaces(), extraWorkspaces);
            // 先校验失败策略，再应用普通任务依赖或收尾执行条件。
            applyRunControl(task, node, runAfter.get(node.id()));
            if (node.isFinally()) {
                finallyTasks.add(task);
            } else {
                tasks.add(task);
            }
        }
        // 共享工作区始终排在首位，没有收尾任务时省略 finally。
        return buildPipelineSpec(tasks, finallyTasks, workspaceClaimName, extraWorkspaces);
    }

    /** 按画布顺序索引节点，保留后续环检测的起点顺序。 */
    private static Map<String, CanvasNode> validateNodes(PipelineCanvas canvas) {
        if (canvas == null || canvas.nodes() == null || canvas.nodes().isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "流水线至少要有一个节点");
        }
        Map<String, CanvasNode> byId = new LinkedHashMap<>();
        for (CanvasNode node : canvas.nodes()) {
            PipelineNodeId.validate(node == null ? null : node.id());
            if (byId.put(node.id(), node) != null) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "节点 id 重复：" + node.id());
            }
        }
        return byId;
    }

    /** 逐条检查起点和终点。多个上游汇合时按连线首次出现的顺序去重。 */
    private static Map<String, Set<String>> resolveDependencies(Map<String, CanvasNode> byId, List<CanvasEdge> edges) {
        Map<String, Set<String>> runAfter = new LinkedHashMap<>();
        for (CanvasEdge edge : edges) {
            CanvasNode from = byId.get(edge.from());
            if (from == null) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                        "连线指向了不存在的节点：" + edge.from());
            }
            CanvasNode to = byId.get(edge.to());
            if (to == null) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                        "连线指向了不存在的节点：" + edge.to());
            }
            // 收尾任务不能用 runAfter 排序，丢弃连线会让画布与实际执行顺序不符。
            if (from.isFinally() || to.isFinally()) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                        "收尾执行的节点不参与顺序，不能连线：" + (from.isFinally() ? edge.from() : edge.to()));
            }
            runAfter.computeIfAbsent(edge.to(), key -> new LinkedHashSet<>()).add(edge.from());
        }
        return runAfter;
    }

    /** 流水线至少需要一个普通任务，收尾任务不能单独构成流水线。 */
    private static void validateFinallyNodes(List<CanvasNode> nodes) {
        if (nodes.stream().allMatch(CanvasNode::isFinally)) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "全是收尾执行的节点 —— 至少要有一个不在收尾里跑的节点");
        }
    }

    /** 内联任务的 steps 和 results 直接放在 taskSpec 下，嵌入 spec 子字段会导致执行面找不到步骤。 */
    private static PipelineTask renderTask(CanvasNode node, RenderedStep rendered) {
        EmbeddedTask taskSpec = new EmbeddedTask();
        taskSpec.setSteps(rendered.steps());
        if (!rendered.results().isEmpty()) {
            taskSpec.setResults(rendered.results());
        }

        PipelineTask task = new PipelineTask();
        task.setName(node.id());
        // 空白名称沿用旧画布的省略行为，不影响日志和运行状态使用的任务名。
        String displayName = displayNameOf(node);
        if (displayName != null) {
            task.setDisplayName(displayName);
        }
        task.setTaskSpec(taskSpec);
        return task;
    }

    /** 每个任务只挂载自己的额外工作区，流水线级只需收集对应的名称。 */
    private static void bindTaskWorkspaces(PipelineTask task, String workspaceClaimName,
                                           List<WorkspaceRef> workspaces, Set<String> extraWorkspaces) {
        List<WorkspaceDeclaration> declarations = new ArrayList<>();
        List<WorkspacePipelineTaskBinding> bindings = new ArrayList<>();
        // 节点脚本使用固定的 /workspace，默认挂载位置会让下游读不到共享卷上的构建产物。
        declarations.add(declaration(workspaceClaimName, WORKSPACE_MOUNT));
        bindings.add(taskWorkspaceBinding(workspaceClaimName, null));
        for (WorkspaceRef extra : workspaces) {
            extraWorkspaces.add(extra.name());
            // 凭据和缓存各自指定挂载点，不能统一使用凭据目录。
            declarations.add(declaration(extra.name(), extra.mountPath()));
            // 子目录属于任务对工作区的绑定，同一运行里的不同任务可以复用工作区名。
            bindings.add(taskWorkspaceBinding(extra.name(), extra.subPath()));
        }
        task.getTaskSpec().setWorkspaces(declarations);
        // 脚本直接使用挂载路径，必须将声明逐项绑定到流水线的同名工作区。
        task.setWorkspaces(bindings);
    }

    /** 两类任务都允许失败后继续。普通任务按前置依赖运行，收尾任务按聚合状态决定是否执行。 */
    private static void applyRunControl(PipelineTask task, CanvasNode node, Set<String> after) {
        if (node.onError() != null && !node.onError().isBlank()) {
            if (!CONTINUE.equals(node.onError())) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                        "节点 " + node.id() + " 的失败处理认不出来：" + node.onError()
                                + "（只能是 " + CONTINUE + "）");
            }
            task.setOnError(CONTINUE);
        }

        if (node.isFinally()) {
            // 只有收尾任务使用聚合状态，始终执行时省略 when。
            WhenExpression when = finallyWhenOf(node);
            if (when != null) {
                task.setWhen(List.of(when));
            }
            return;
        }
        // 没有前置连线时保留默认并发行为。
        if (after != null && !after.isEmpty()) {
            task.setRunAfter(new ArrayList<>(after));
        }
    }

    /** 声明本次画布实际使用的工作区，保留普通任务和收尾任务各自的画布顺序。 */
    private static PipelineSpec buildPipelineSpec(List<PipelineTask> tasks, List<PipelineTask> finallyTasks,
                                                  String workspaceClaimName, Set<String> extraWorkspaces) {
        List<PipelineWorkspaceDeclaration> declared = new ArrayList<>();
        declared.add(pipelineWorkspace(workspaceClaimName));
        for (String extra : extraWorkspaces) {
            declared.add(pipelineWorkspace(extra));
        }
        PipelineSpec spec = new PipelineSpec();
        spec.setTasks(tasks);
        if (!finallyTasks.isEmpty()) {
            spec.setFinally(finallyTasks);
        }
        spec.setWorkspaces(declared);
        return spec;
    }

    /**
     * 收尾节点的执行时机 → Tekton 的 {@code when}（{@code null} = 总是执行，不写 {@code when}）。
     *
     * <p>⚠️ <b>为什么条件只能写在这里</b>（2026-10-16 用 {@code --dry-run=server} 实测）：
     * {@code tasks[]} 里的 {@code when} **一律不能引用任务的执行状态** —— 单个的
     * {@code $(tasks.X.status)} 与聚合的 {@code $(tasks.status)} 都拒，原话是
     * <i>pipeline tasks can not refer to execution status of any other pipeline task or
     * aggregate status of tasks</i>。执行状态条件**只有 finally 能用**。
     * 于是「失败/成功如何走」的落点就是：普通节点上的 {@code onError} + 收尾节点上的这个 {@code when}。
     *
     * <p>⚠️ {@link #WHEN_FAILED} 有意**不**写 {@code values: ["Failed"]}：
     * 聚合值的档位是 {@code Succeeded / Completed / Failed / None}，而 {@code Completed}
     * 那一档是「有任务被跳过」—— 平台上唯一能造成跳过的原因就是上游失败（{@code tasks[]} 里的
     * {@code when} 我们根本不渲染），所以「不是全成功、也不是全跳过」才是在任何档位口径下
     * 都成立的「前面失败了」。
     */
    private static WhenExpression finallyWhenOf(CanvasNode n) {
        String timing = n.finallyWhen();
        if (timing == null || timing.isBlank() || WHEN_ALWAYS.equals(timing)) {
            return null;
        }
        WhenExpression when = new WhenExpression();
        when.setInput(AGGREGATE_STATUS);
        if (WHEN_SUCCEEDED.equals(timing)) {
            when.setOperator("in");
            when.setValues(List.of("Succeeded"));
        } else if (WHEN_FAILED.equals(timing)) {
            when.setOperator("notin");
            when.setValues(List.of("Succeeded", "None"));
        } else {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "节点 " + n.id() + " 的收尾时机认不出来：" + timing
                            + "（只能是 " + WHEN_ALWAYS + " / " + WHEN_FAILED + " / " + WHEN_SUCCEEDED + "）");
        }
        return when;
    }

    /**
     * 节点的显示名（用户起的，可中文）。没起名（null / 空 / 只有空白）返回 {@code null} ——
     * 于是**不写 displayName**，渲染结果与加这个字段之前逐字节一致（老画布渲染出来不会变样）。
     */
    private static String displayNameOf(CanvasNode n) {
        String name = n.name();
        return name == null || name.isBlank() ? null : name.trim();
    }

    /** 不指定 workspace 时按同名绑定，凭据任务再通过 subPath 选定连接目录。 */
    private static WorkspacePipelineTaskBinding taskWorkspaceBinding(String name, String subPath) {
        WorkspacePipelineTaskBinding binding = new WorkspacePipelineTaskBinding();
        binding.setName(name);
        binding.setSubPath(subPath);
        return binding;
    }

    private static WorkspaceDeclaration declaration(String name, String mountPath) {
        WorkspaceDeclaration wd = new WorkspaceDeclaration();
        wd.setName(name);
        if (mountPath != null) {
            // 挂载点是**约定**：节点脚本里写死了 /creds/... —— 改这里要同时改那两个节点
            wd.setMountPath(mountPath);
        }
        return wd;
    }

    private static PipelineWorkspaceDeclaration pipelineWorkspace(String name) {
        PipelineWorkspaceDeclaration ws = new PipelineWorkspaceDeclaration();
        ws.setName(name);
        return ws;
    }

    /**
     * 环检测（DFS 三色）。**必须做** —— Tekton 侧对环的处理不是我们想要的失败形态，
     * 而且一个带环的画布根本表达不了「谁先跑」。
     */
    private static void rejectCycles(Set<String> ids, List<CanvasEdge> edges) {
        Map<String, List<String>> adj = new LinkedHashMap<>();
        for (String id : ids) {
            adj.put(id, new ArrayList<>());
        }
        for (CanvasEdge e : edges) {
            adj.get(e.from()).add(e.to());
        }
        Set<String> finished = new LinkedHashSet<>();
        for (String id : ids) {
            if (!finished.contains(id)) {
                checkCycle(id, adj, finished);
            }
        }
    }

    /** 按画布顺序深度遍历，显式保留每个节点的连线进度，长链路也不占用递归调用栈。 */
    private static void checkCycle(String start, Map<String, List<String>> adj, Set<String> finished) {
        LinkedHashMap<String, Iterator<String>> path = new LinkedHashMap<>();
        path.put(start, adj.get(start).iterator());
        while (!path.isEmpty()) {
            Iterator<String> children = path.lastEntry().getValue();
            if (!children.hasNext()) {
                // 当前节点的下游已全部检查，其他分支再次到达该节点时可直接跳过。
                finished.add(path.pollLastEntry().getKey());
                continue;
            }
            String next = children.next();
            if (finished.contains(next)) {
                continue;
            }
            if (path.containsKey(next)) {
                // 仅保留从闭环节点开始的路径，避免提示指向进入环路之前的节点。
                List<String> cycle = path.keySet().stream().dropWhile(node -> !next.equals(node)).toList();
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                        "流水线存在环路，请检查连线：" + String.join(" → ", cycle) + " → " + next);
            }
            path.put(next, adj.get(next).iterator());
        }
    }
}

package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.PipelineDTO;
import com.coding.common.models.page.PageResult;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.models.pipeline.PipelineRunLogDTO;
import com.coding.common.models.pipeline.PipelineRetryPlanDTO;
import com.coding.common.models.pipeline.PipelineRetryWorkspaceDTO;
import com.coding.common.models.pipeline.PipelineRetryWorkspacesDTO;
import com.coding.common.models.pipeline.PipelineStepRefDTO;
import com.coding.common.security.AuthContext;
import com.coding.common.utils.ULIDGenerator;
import com.github.pagehelper.PageHelper;
import com.github.pagehelper.PageInfo;
import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.data.models.system.PlatformPipelineRunLog;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.platformapi.models.PipelineFilePatchDTO;
import com.coding.platformapi.models.PipelineRunContext;
import com.coding.platformapi.models.PipelineSourceRefDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 触发、取消与运行历史。
 *
 * <h2>⚠️ 顺序是这两条链的全部价值</h2>
 * <ol>
 *   <li><b>触发：先生成 run 名 → 先落库 → 再创建</b>（spec §4.5①）。
 *       反过来做的话，创建成功而落库失败的那个窗口里，**那个运行就没人知道了** ——
 *       集群里有对象、库里没记录，归档的回调带着一个平台不认识的 run 名回来。
 *       run 名由平台先生成，幂等键就从源头有了。</li>
 *   <li><b>取消：先抓日志 → 再取消</b>（spec §4.2）。Tekton 取消时会自己把 Pod 删掉，
 *       那之后日志就没了 —— 这条顺序是「取消之后日志仍然看得到」的全部依据。</li>
 * </ol>
 *
 * <h2>⚠️ 本类不渲染</h2>
 * 合并本次参数并裁剪画布后，交给 k8s-server 渲染。连接引用仍逐条授权。
 */
@Slf4j
@Service
public class PipelineRunService {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");
    private static final String ALNUM = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * k8s 注入的日志时间戳前缀：**行首**的 RFC3339Nano（UTC {@code Z}）+ 空白。
     *
     * <p>⚠️ 只认 {@code Z}：认 {@code +08:00} 的话，应用自己打在行首的时间戳会被当成 k8s 的剥掉。
     * 与前端 {@code PodLogDialog} 那条正则同一套口径（两边都改才不算走偏）。
     */
    private static final Pattern TS_PREFIX =
            Pattern.compile("^(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?Z)[ \t]+");

    /** 「整串就是个时间戳」的拆解式：{@code 前面 + .小数 + 时区} —— 给 {@link #normTs} 补零用。 */
    private static final Pattern TS_PREFIX_FULL =
            Pattern.compile("^(.*?)(\\.\\d+)?(Z|[+-]\\d{2}:?\\d{2})?$");

    private final PlatformPipelineRunMapper runMapper;
    private final PipelineRunRecordWriter records;
    private final PlatformPipelineRunLogMapper logMapper;
    private final K8sPipelineClient k8s;
    private final CredentialService credentials;
    private final NamespaceAccessGuard access;
    /** git 节点的源码解析（sha 预览 / 触发时落库）。 */
    private final SourcePreviewService sourcePreview;
    private final PipelineAutoDeployService deployment;
    private final PipelineCapabilityService capability;
    /**
     * 只用来取「**调用者是谁**」—— 连接授权按它判（见 {@link #resolveConnections}）。
     * K8s 侧的身份仍然用 {@code ctx.tenantId()}，两者不能混。
     */
    private final AuthContext auth;

    public PipelineRunService(PlatformPipelineRunMapper runMapper,
                              PlatformPipelineRunLogMapper logMapper,
                              K8sPipelineClient k8s,
                              CredentialService credentials,
                              NamespaceAccessGuard access,
                              SourcePreviewService sourcePreview,
                              AuthContext auth,
                              PipelineRunRecordWriter records,
                              @Lazy PipelineAutoDeployService deployment,
                              PipelineCapabilityService capability) {
        this.deployment = deployment;
        this.capability = capability;
        this.records = records;
        this.runMapper = runMapper;
        this.logMapper = logMapper;
        this.k8s = k8s;
        this.credentials = credentials;
        this.access = access;
        this.sourcePreview = sourcePreview;
        this.auth = auth;
    }

    /** 兼容旧调用点：不屏蔽任何节点。 */
    public String run(PipelineDTO pipeline, String user, PipelineRunContext ctx) {
        return run(pipeline, user, ctx, List.of());
    }

    /**
     * 触发一次运行。
     *
     * @param pipeline 已经载入并校验过归属的流水线定义
     * @param user 运行记录中的触发人
     * @param ctx 本次运行使用的租户、集群及命名空间
     * @param maskedNodeIds 要屏蔽的节点标识，连同其下游一起排除，为空时保留全部节点
     * @return 集群里的 PipelineRun 名（= 归档幂等键）
     */
    public String run(PipelineDTO pipeline, String user, PipelineRunContext ctx,
                      List<String> maskedNodeIds) {
        return run(pipeline, user, ctx, maskedNodeIds, Map.of());
    }

    /**
     * 触发运行，可将预览确认的 Git 提交固定到对应节点。
     *
     * @param pipeline 已加载的流水线定义，提供待执行画布
     * @param user 本次运行的触发人
     * @param ctx 本次运行使用的租户、集群及命名空间
     * @param maskedNodeIds 要屏蔽的节点标识，连同其下游一起排除，为空时保留全部节点
     * @param pinnedShas 节点标识到完整提交 SHA 的映射，已屏蔽节点的记录忽略，无法取得指定提交时构建失败
     * @return 集群里的 PipelineRun 名（= 归档幂等键）
     */
    public String run(PipelineDTO pipeline, String user, PipelineRunContext ctx,
                      List<String> maskedNodeIds, Map<String, String> pinnedShas) {
        return run(pipeline, user, ctx, maskedNodeIds, pinnedShas, null);
    }

    /**
     * 结合运行上下文和构建参数启动流水线。
     *
     * @param pipeline 本次执行的流水线定义
     * @param user 触发运行的用户
     * @param ctx 本次运行的上下文
     * @param maskedNodeIds 本次屏蔽的画布节点标识
     * @param pinnedShas 固定的代码提交标识
     * @param parameters 本次构建参数
     * @return 本次运行的名称
     */
    public String run(PipelineDTO pipeline, String user, PipelineRunContext ctx,
                      List<String> maskedNodeIds, Map<String, String> pinnedShas, PipelineRunParameters parameters) {
        capability.requireRun(ctx.clusterId());
        String canvas = pipeline.getCanvasJson();
        Set<String> masked = PipelineCanvasMask.maskedClosure(canvas, maskedNodeIds);
        if (parameters != null) {
            canvas = parameters.apply(canvas, masked, false);
        }
        // ⚠️ 落库的是**完整画布**（详情页要画全图）；发给 k8s-server 的是**裁剪后的子画布**。
        //    这两者从本批起有意不同，别以为写错了。
        String toRun = PipelineCanvasMask.trim(canvas, allBut(canvas, masked), null);

        // 钉住的提交：**形状不对就拒**（不会静默丢掉一个用户以为生效的 pin）；
        // 不在本次要跑的画布里的节点（被屏蔽）直接忽略。
        Map<String, String> pins = sanitizePins(toRun, pinnedShas);
        boolean deploy = parameters != null && parameters.autoDeploy() != null;
        if (deploy && sourcePreview.gitNodes(toRun).stream().anyMatch(node -> !pins.containsKey(node.nodeId()))) {
            throw PipelineCanvasMask.invalid("自动部署前必须确认所有参与构建的 Git 提交，请重新预览源码");
        }

        // ① 解析连接：**逐条校授权 + 解密**（绕过前端直接打接口也一样）。
        //    只解析**本次真要跑**的子画布 —— 被屏蔽节点的连接不要求授权（它这次不跑）。
        List<PipelineConnectionRef> connections =
                resolveConnections(toRun, auth.hatTenantId());

        // ② 先生成名字：**幂等键从源头就有**
        String runName = generateRunName(pipeline.getName());

        // ③ 先落库。画布一并留在这行上：集群对象归档后就被删，而流水线**之后还会被改** ——
        //    没有这一份，历史运行详情画的是今天的流水线
        PlatformPipelineRun row = new PlatformPipelineRun();
        row.setId(ULIDGenerator.generateULID());
        row.setPipelineId(pipeline.getId());
        row.setTenantId(ctx.tenantId());
        row.setClusterId(ctx.clusterId());
        row.setNamespace(ctx.namespace());
        row.setCanvasJson(canvas);
        row.setRunName(runName);
        // 首次运行按运行名确定工作区 PVC，后续断点重试会沿用该名称。
        row.setWorkspacePvc(workspacePvcName(runName));
        // 保存已展开的屏蔽范围，供重试计划排除本次未参与执行的节点。
        row.setMaskedNodesJson(masked.isEmpty() ? null : jsonArray(masked));
        // 本次运行的源码信息：**触发时就落库**。归档会把集群侧对象全删掉，而「这次构建的是哪个
        // commit」「上次成功的是什么」只有这一份能留住的记录（预览的基线也读它）。
        // ⚠️ 解析失败不挡运行 —— 预览是附加信息，不是运行前提。
        row.setSourceJson(sourcePreview.sourceJsonOrNull(
                pipeline.getId(), toRun, auth.hatTenantId(), pins));
        row.setAttemptNo(1);
        row.setStatus("RUNNING");
        row.setTriggeredBy(user);
        if (parameters != null) {
            row.setParametersJson(JSON.writeValueAsString(parameters));
        }
        if (deploy) {
            // 在创建运行记录前校验自动部署目标，并临时保存本次发布所需的授权。
            deployment.prepare(row, parameters.autoDeploy());
        }
        try {
            // 先登记运行和工作区，执行面创建资源前已有可追踪的运行标识。
            runMapper.insert(row);
        } catch (RuntimeException e) {
            if (deploy) {
                // 插入运行记录失败时撤销本次暂存的部署授权。
                deployment.forget(runName);
            }
            throw e;
        }

        // ④ 再创建。失败就把刚写的那行撤掉 —— 库里不能留一条 RUNNING 的孤儿
        try {
            if (pins.isEmpty()) {
                // 未指定提交时创建新的工作区，Git 节点按画布声明的引用执行。
                k8s.createRun(ctx.clusterId(), ctx.tenantId(), ctx.namespace(),
                        runName, toRun, connections, workspacePvcName(runName), false);
            } else {
                // 将校验后的提交映射随运行一起下发，避免预览后分支移动导致构建内容变化。
                k8s.createRun(ctx.clusterId(), ctx.tenantId(), ctx.namespace(),
                        runName, toRun, connections, workspacePvcName(runName), false, pins);
            }
        } catch (RuntimeException e) {
            log.warn("创建 PipelineRun 失败，回滚刚落的库：{}", runName, FailureDiagnostics.diagnostic(e));
            if (deploy) {
                // 执行面创建请求失败时同时清理临时部署授权。
                deployment.forget(runName);
            }
            // 按本次新建的记录 ID 撤销登记，避免留下无对应执行的运行中记录。
            runMapper.deleteById(row.getId());
            throw e;
        }
        return runName;
    }

    /** 平台给这条运行（链）定的工作区 PVC 名。 */
    public static String workspacePvcName(String runName) {
        return "platform-pipeline-ws-" + runName;
    }

    /** 画布全部节点去掉屏蔽闭包 —— 本次要跑的节点集合。 */
    private static Set<String> allBut(String canvasJson, Set<String> masked) {
        // 从原画布的全部节点中扣除屏蔽集合，得到实际参与运行的节点。
        Set<String> keep = new LinkedHashSet<>(PipelineCanvasMask.idsOf(PipelineCanvasMask.parse(canvasJson)));
        keep.removeAll(masked);
        return keep;
    }

    /** 节点 id 列表 → JSON 数组（库里的两列都是这个形状）。 */
    static String jsonArray(Collection<String> ids) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (String id : ids) {
            if (!first) {
                sb.append(',');
            }
            sb.append('"').append(id).append('"');
            first = false;
        }
        return sb.append(']').toString();
    }

    /**
     * 重试计划（只读）。**前端据此决定按钮与对话框内容** —— 断点规则不在这里重算。
     */
    public PipelineRetryPlanDTO retryPlan(String runName, String tenantId) {
        PlatformPipelineRun row = requireRun(runName);
        // 先检查运行状态、工作区记录和 Tekton 能力，已明确不能重试时省去远端查询。
        String blockedReason = retryBlockedReason(row);
        if (blockedReason == null) {
            // 记录中保留的 PVC 可能已经释放或正在删除，预览前还需查询实际工作区。
            PipelineRetryWorkspaceDTO workspace =
                    k8s.retryWorkspace(row.getClusterId(), tenantId, row.getNamespace(), row.getWorkspacePvc());
            if (workspace == null) {
                blockedReason = "工作区已释放，请重新运行整条流水线";
            }
            else if (workspace.deleting()) {
                blockedReason = "工作区正在清理，请重新运行整条流水线";
            }
        }
        if (blockedReason != null) {
            return new PipelineRetryPlanDTO(false, blockedReason, List.of(), List.of(), List.of(), Map.of());
        }
        // 合并当前步骤结果和此前沿用的成功节点，作为判断断点的有效状态。
        Map<String, String> status = effectiveStatus(row);
        // 从运行记录还原已屏蔽节点，避免将主动跳过的步骤识别为失败。
        Set<String> masked = parseIds(row.getMaskedNodesJson());
        // 用原画布、有效状态和屏蔽集合计算可选断点及重跑范围。
        PipelineCanvasMask.Plan plan = PipelineCanvasMask.plan(row.getCanvasJson(), status, masked);

        Set<String> reused = new LinkedHashSet<>();
        status.forEach((id, st) -> {
            if ("SUCCEEDED".equals(st) && !plan.runNodeIds().contains(id) && !masked.contains(id)) {
                reused.add(id);
            }
        });
        return new PipelineRetryPlanDTO(true, null,
                List.copyOf(plan.retryable()), List.copyOf(plan.runNodeIds()),
                List.copyOf(reused), plan.blocked());
    }

    /**
     * 从断点继续：新建一条只跑「所有断点子树」的运行，沿用父运行的工作区。
     *
     * <p>⚠️ 范围**由服务端算**；客户端只给「从哪个断点开始」，而且它必须在可点集合里。
     */
    public String retry(String runName, String nodeId, String user, PipelineRunContext ctx) {
        PlatformPipelineRun parent = requireRun(runName);
        // 执行重试前重新判断父运行是否允许续跑，预览结果不能替代本次校验。
        String blockedReason = retryBlockedReason(parent);
        if (blockedReason != null) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, blockedReason);
        }
        // 重新合并父运行的步骤状态和已沿用节点，不直接采信预览结果。
        Map<String, String> status = effectiveStatus(parent);
        // 继承父运行的屏蔽范围，重试不会启用原先跳过的分支。
        Set<String> masked = parseIds(parent.getMaskedNodesJson());
        // 重新计算允许重试的起点，拒绝从未满足上游条件的节点启动。
        PipelineCanvasMask.Plan plan = PipelineCanvasMask.plan(parent.getCanvasJson(), status, masked);
        if (!plan.retryable().contains(nodeId)) {
            String why = plan.blocked().get(nodeId);
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    why == null ? "这个节点不能作为重试起点：" + nodeId : why);
        }

        // 重试收尾节点时只执行该节点，普通节点的重跑范围由重试计划决定。
        boolean finallyTarget = PipelineCanvasMask.isFinally(parent.getCanvasJson(), nodeId);
        Set<String> toRun = finallyTarget ? Set.of(nodeId) : plan.runNodeIds();
        // 按实际重跑范围裁剪父画布，单独重跑收尾节点时只保留该节点。
        String trimmed = PipelineCanvasMask.trim(parent.getCanvasJson(), toRun,
                finallyTarget ? nodeId : null);
        // 仅为裁剪后仍要执行的节点解析连接，使用当前登录身份核对凭据权限。
        List<PipelineConnectionRef> connections =
                resolveConnections(trimmed, auth.hatTenantId());

        // 沿用集合只包含本次不重跑且未被屏蔽的成功节点。
        Set<String> reused = new LinkedHashSet<>();
        status.forEach((id, st) -> {
            if ("SUCCEEDED".equals(st) && !toRun.contains(id) && !masked.contains(id)) {
                reused.add(id);
            }
        });

        // 从父运行名去掉时间和随机后缀，再生成本次重试独立的运行名。
        String newRunName = generateRunName(baseNameOfRun(parent.getRunName()));
        PlatformPipelineRun row = new PlatformPipelineRun();
        row.setId(ULIDGenerator.generateULID());
        row.setPipelineId(parent.getPipelineId());
        row.setTenantId(ctx.tenantId());
        row.setClusterId(parent.getClusterId());
        row.setNamespace(parent.getNamespace());
        row.setCanvasJson(parent.getCanvasJson());
        row.setRunName(newRunName);
        row.setParentRunId(parent.getId());
        row.setAttemptNo((parent.getAttemptNo() == null ? 1 : parent.getAttemptNo()) + 1);
        row.setRetryFromNode(nodeId);
        row.setMaskedNodesJson(masked.isEmpty() ? null : jsonArray(masked));
        row.setReusedNodesJson(reused.isEmpty() ? null : jsonArray(reused));
        row.setWorkspacePvc(parent.getWorkspacePvc());
        // 重试是**同一条链**：源码信息沿用父运行（它记的就是这块工作区里的那份代码）。
        // 同时把父运行钉住的 sha 继续钉给本次要跑的 git 节点 —— 重试不该在「同一块工作区」上
        // 悄悄换成仓库现在的 tip。
        row.setSourceJson(parent.getSourceJson());
        // 继承父运行的构建参数，移除只对原运行有效的自动部署授权。
        row.setParametersJson(PipelineRunParameters.forRetry(parent.getParametersJson()));
        // 从父运行源码快照恢复提交，只保留本次仍需执行的 Git 节点。
        Map<String, String> pins = sanitizePins(trimmed, pinsOf(parent.getSourceJson()));
        row.setStatus("RUNNING");
        row.setTriggeredBy(user);
        // 在写入重试记录的事务中锁定父运行并复核 ID，避免关联到同名的其他运行。
        records.insertRetry(runName, row);

        try {
            if (pins.isEmpty()) {
                // 未固定提交时也复用父运行的工作区，避免重建已成功步骤的输出。
                k8s.createRun(ctx.clusterId(), ctx.tenantId(), ctx.namespace(),
                        newRunName, trimmed, connections, parent.getWorkspacePvc(), true);
            } else {
                // 重用父运行的工作区，并将恢复出的 Git 提交随裁剪后的画布下发。
                k8s.createRun(ctx.clusterId(), ctx.tenantId(), ctx.namespace(),
                        newRunName, trimmed, connections, parent.getWorkspacePvc(), true, pins);
            }
        } catch (RuntimeException e) {
            log.warn("创建重试运行失败，回滚刚落的库：{}", newRunName, FailureDiagnostics.diagnostic(e));
            // 创建请求可能已经抵达集群。响应失败时保留卷，由 TTL 兜底。
            runMapper.deleteById(row.getId());
            throw e;
        }
        return newRunName;
    }

    /** 整条运行能不能重试；能 → null，不能 → 原因。 */
    private String retryBlockedReason(PlatformPipelineRun row) {
        if ("RUNNING".equals(row.getStatus())) {
            return "这条运行还在跑，等它结束之后再重试";
        }
        if ("SUCCEEDED".equals(row.getStatus())) {
            return "这次运行成功了 —— 工作区已释放，不能再从中间重试；要重跑就整条重来";
        }
        if (row.getWorkspacePvc() == null || row.getWorkspacePvc().isBlank()) {
            return "这条运行产生于工作区保留功能上线之前，没有可续跑的工作区；要重跑就整条重来";
        }
        return capability.tektonUnavailableReason(row.getClusterId());
    }

    /** 有效状态 = 本运行自己的结果 ∪ 沿用集合（沿用的一定是 SUCCEEDED）。 */
    static Map<String, String> effectiveStatus(PlatformPipelineRun row) {
        Map<String, String> out = new LinkedHashMap<>();
        String steps = row.getStepsJson();
        // 没有本轮步骤时仍需在下方回填复用成功的节点。
        String[] parts = steps == null || steps.isBlank() ? new String[0] : steps.split(",");
        for (String part : parts) {
            int at = part.indexOf('=');
            if (at <= 0) {
                continue;
            }
            String id = nodeIdOf(part.substring(0, at).trim(), row.getRunName());
            String st = part.substring(at + 1).trim();
            if (id != null && !id.isBlank() && !st.isBlank()) {
                out.put(id, st);
            }
        }
        for (String id : parseIds(row.getReusedNodesJson())) {
            out.put(id, "SUCCEEDED");
        }
        return out;
    }

    /** 运行名的「流水线名部分」：`<name>-yyyyMMddHHmmss-xxxx` → `<name>`。 */
    static String baseNameOfRun(String runName) {
        Matcher m = Pattern
                .compile("^(.*)-\\d{14}-[a-z0-9]{4}$").matcher(runName == null ? "" : runName);
        return m.matches() ? m.group(1) : "pipeline";
    }

    /** `["a","b"]` → {"a","b"}；空/坏内容 → 空集合（库里的旧行可能没有这一列）。 */
    static Set<String> parseIds(String json) {
        if (json == null || json.isBlank()) {
            return Set.of();
        }
        try {
            Set<String> out = new LinkedHashSet<>();
            for (JsonNode n : JSON.readTree(json)) {
                String id = n.asString("");
                if (id != null && !id.isBlank()) {
                    out.add(id);
                }
            }
            return out;
        } catch (Exception e) {
            return Set.of();
        }
    }

    /** 本命名空间里保留中的工作区（给列表页那一行）。 */
    public PipelineRetryWorkspacesDTO retryWorkspaces(
            String clusterId, String namespace, String tenantId) {
        // 先核验命名空间访问权，再读取该空间内的重试工作区。
        access.assertAccessible(clusterId, namespace);
        // 先读卷再核对运行。新任务先落库再建卷，重试链上的运行还会共享同一个卷。
        List<PipelineRetryWorkspaceDTO> workspaces = k8s.listRetryWorkspaces(clusterId, tenantId, namespace);
        // 按 PVC 名汇总所有运行中的占用，避免清理重试链上共享的工作区。
        Set<String> inUse = new LinkedHashSet<>(runMapper.selectRunningWorkspacePvcs(clusterId, namespace));
        List<PipelineRetryWorkspaceDTO> free = workspaces.stream()
                .filter(item -> !item.deleting() && !inUse.contains(item.name()))
                .toList();
        int deleting = (int) workspaces.stream().filter(PipelineRetryWorkspaceDTO::deleting).count();
        long total = free.stream().mapToLong(PipelineRetryWorkspaceDTO::sizeBytes).sum();
        return new PipelineRetryWorkspacesDTO(free.size(), total, free, deleting);
    }

    /** 清掉全部待重试工作区。⚠️ 清掉之后那些运行就**不能**再从断点继续了。 */
    public void clearRetryWorkspaces(String clusterId, String namespace, String tenantId) {
        // 只处理当前可清理的工作区，运行中使用的卷和已在删除的卷已被排除。
        for (PipelineRetryWorkspaceDTO item : retryWorkspaces(clusterId, namespace, tenantId).items()) {
            k8s.deleteRetryWorkspace(clusterId, tenantId, namespace, item.name());
        }
    }

    /**
     * 取消一次运行。**先抓日志、再取消**（spec §4.2）—— 顺序反了那次运行的日志就没了
     * （Tekton 取消时会自己把 Pod 删掉）。
     *
     * <p>⚠️ 这条路径**有用户身份**（发起取消的那个人），所以抓快照走的是带 token 的
     * `/pipelineruns/{name}/snapshot`；而 watch 驱动的归档是 k8s-server 侧自己抓的
     * （它开 watch，收到终结事件时快照就在手上），平台不需要为后台调用另造身份。
     */
    public void cancel(String runName, PipelineRunContext ctx) {
        requireRun(runName);
        // ⚠️ 编排（**先抓日志、再取消**）在 k8s-server 侧：Tekton 取消时会自己删 Pod，
        //    顺序反了那次运行的日志就没了。本方法只做归属校验与转发。
        k8s.cancelRun(ctx.clusterId(), ctx.tenantId(), ctx.namespace(), runName);
    }

    /**
     * 运行历史。**只读库** —— 集群里的对象归档后已经删了（spec §4.3）。
     *
     * <p>分页走 PageHelper：page/size 都给了才 {@code startPage}，否则返回全量
     * （详情页「按 id 找 parent 名」依赖全量）。total 取 PageHelper 的 count 查询；不分页时 = 行数。
     */
    public PageResult<PlatformPipelineRun> list(String pipelineId, PipelineRunContext ctx, Integer page, Integer size) {
        boolean paged = page != null && size != null;
        if (paged) {
            PageHelper.startPage(page, size);
        }
        List<PlatformPipelineRun> rows = runMapper.listByPipeline(pipelineId, ctx.clusterId(), ctx.namespace());
        long total = paged ? new PageInfo<>(rows).getTotal() : rows.size();
        return PageResult.of(rows, total);
    }

    /**
     * 删掉一条运行记录（用户 2026-10-16 要的「运行历史删除」）。
     *
     * <p>记录与日志提交删除后检查工作区。任一运行仍引用它就保留，最后一个引用消失时释放。
     *
     * <p>⚠️ <b>还在跑的那条拒删</b>：它的归档回写还要落在这行上（删了就是「归档落在不存在的行」，
     * 静默丢掉一次运行的结论），而集群里那次运行还在跑 —— 用户想停的是运行本身，不是它的记录。
     * 先取消，等它终结即可。
     *
     * <p>⚠️ **先删日志行、再删运行行**（同 {@code PipelineRetentionService}）：本仓不加外键、
     * 级联靠代码，顺序反了会留下一堆没人认领的日志行。
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void delete(String runName) {
        PlatformPipelineRun row = requireRun(runName);       // 存在性 + 命名空间边界都在这条里
        if ("RUNNING".equals(row.getStatus())) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "这条运行还在跑，先取消它，等结束之后再删：" + runName);
        }
        if ("WAITING".equals(row.getDeployStatus()) || "DEPLOYING".equals(row.getDeployStatus())) {
            throw PipelineCanvasMask.invalid("自动部署尚未结束，请稍后删除运行记录");
        }
        if (records.deleteHistory(row.getId())) {
            // 只在历史记录删除成功后检查共享引用，其他运行仍在使用的 PVC 继续保留。
            releaseIfUnreferenced(row);
        }
    }

    private void releaseIfUnreferenced(PlatformPipelineRun row) {
        String claim = row.getWorkspacePvc();
        if (claim == null || claim.isBlank()) {
            return;
        }
        try {
            // 多次重试可能共用同一个 PVC。删除历史记录后，只有同集群、同空间内已无引用才释放工作区。
            if (!runMapper.hasWorkspaceReference(row.getClusterId(), row.getNamespace(), claim)) {
                k8s.deleteRetryWorkspace(row.getClusterId(), row.getTenantId(), row.getNamespace(), claim);
            }
        } catch (RuntimeException e) {
            log.warn("检查或释放工作区失败，等待 TTL 回收：{}/{}/{}",
                    row.getClusterId(), row.getNamespace(), claim, FailureDiagnostics.diagnostic(e));
        }
    }

    /**
     * 按运行状态读取日志。运行中从集群读取，其他状态查询归档记录。
     *
     * <p>实时日志去除时间戳前缀后展示，按时间戳生成下一轮游标。增量读取无法取得游标时，重新读取整段供调用方替换。
     *
     * @param runName 要读取日志的 PipelineRun 名称
     * @param nodeName 用于筛选日志的画布节点标识，留空时合并各节点日志
     * @param ctx 读取实时步骤及容器日志所用的租户、集群和命名空间
     * @param maxBytes 实时查询中每次读取单个容器日志的字节上限，归档查询不使用此值
     * @param sinceTime 上一轮实时查询返回的时间游标，留空时从头读取，归档查询忽略此参数
     */
    public PipelineRunLogDTO logs(String runName, String nodeName, PipelineRunContext ctx,
                                  int maxBytes, String sinceTime) {
        PlatformPipelineRun row = requireRun(runName);
        // 段头是**给人看**的那一行 —— 用用户起的名字（见 displayNames）。⚠️ 过滤键仍是 id
        Map<String, String> names = displayNames(row.getCanvasJson());
        if (!"RUNNING".equals(row.getStatus())) {
            // 老运行的日志行键里带着运行名前缀 —— 归一化要用**库里那行**的运行名（不是调用方给的）
            return PipelineRunLogDTO.whole(archivedLogs(row.getId(), nodeName, names, row.getRunName()));
        }
        return liveLogs(runName, nodeName, ctx, maxBytes, names, sinceTime);
    }

    /**
     * 一次运行里每个节点**现在**的落点（Pod 与容器）—— 运行详情的 DAG 着色用它。
     *
     * <p>⚠️ 它只回答「现在」：归档之后 TaskRun 与 Pod 早被删了，那时的节点状态在 run 行的
     * {@code stepsJson} 里（归档那一刻的快照）。**不把两种来源拼成同一个形状** ——
     * 前端按 run 的状态选一个（这正是 spec §4.3 那条分界线，混起来只会让人分不清看到的是什么时候的事）。
     */
    public List<PipelineStepRefDTO> steps(String runName, PipelineRunContext ctx) {
        PlatformPipelineRun row = requireRun(runName);
        if (!"RUNNING".equals(row.getStatus())) {
            return List.of();
        }
        return k8s.steps(ctx.clusterId(), ctx.tenantId(), ctx.namespace(), runName);
    }

    /**
     * 一次运行**渲染出来的 YAML**（spec §6 的排查利器）。
     *
     * <p>两种来源，还是那条「归档了没有」的分界线：
     * <ul>
     *   <li>还在跑 → 抓集群里那个**真实对象**（含 workspace 绑定与凭据 Secret 名）；</li>
     *   <li>已归档 → 对象已被删，读**归档那一刻抓下来的那一份**（{@code run_yaml}）。
     *       ⚠️ 刻意**不拿今天的画布重渲染**：那会画出一份当年没跑过的东西，
     *       而且对引用了连接的流水线根本渲染不出来（节点拒绝在没有凭据的情况下渲染）。</li>
     * </ul>
     *
     * @return 没有留下时返回 {@code null}（早于本功能上线的老运行）—— 由前端说「没有留下」，
     *         而不是编一份出来冒充
     */
    public String runYaml(String runName, PipelineRunContext ctx) {
        PlatformPipelineRun row = requireRun(runName);
        if ("RUNNING".equals(row.getStatus())) {
            return k8s.runYaml(ctx.clusterId(), ctx.tenantId(), ctx.namespace(), runName);
        }
        return row.getRunYaml();
    }

    private String archivedLogs(String runId, String nodeName, Map<String, String> names, String runName) {
        List<PlatformPipelineRunLog> lines = logMapper.listByRunId(runId);
        if (nodeName != null && !nodeName.isBlank()) {
            lines = lines.stream()
                    .filter(l -> nodeName.equals(nodeIdOf(l.getNodeName(), runName))).toList();
        }
        StringBuilder out = new StringBuilder();
        for (PlatformPipelineRunLog l : lines) {
            // 将归档记录中的节点名还原成画布节点 ID，多段日志用对应名称区分。
            out.append(header(names, nodeIdOf(l.getNodeName(), runName), lines.size() > 1));
            out.append(l.getContent() == null ? "" : l.getContent());
            if (l.getTruncated() != null && l.getTruncated() == 1) {
                out.append("\n\n[日志超过单步上限，已截断]\n");
            }
        }
        return out.toString();
    }

    /**
     * 日志行里那个键 → **画布节点 id**。
     *
     * <p>⚠️ 两种键都认：新的是画布节点 id；2026-10-16 之前归档的是 **TaskRun 名**
     * （{@code <运行名>-<节点 id>}）—— 那时节点名取的是 TaskRun 名（根因见
     * {@code PipelineRunOperations.nodeNameOf}），日志行与 {@code stepsJson} 都记成了它。
     * 不认老键的话，点老运行的节点日志会一条都取不到 —— 用户看到的还是「只能在『全部』里看到」，
     * 等于没修。顺手把老运行的段头也换回用户起的名字（那个长名不是给人看的）。
     */
    private static String nodeIdOf(String stored, String runName) {
        String prefix = runName == null ? null : runName + "-";
        return prefix != null && stored != null && stored.startsWith(prefix)
                ? stored.substring(prefix.length())
                : stored;
    }

    /**
     * 现抓一次运行在集群上的日志。
     *
     * <p>⭐ 增量（{@code sinceTime}）的**去重口径**：只收**严格晚于游标**的行。
     * k8s 的 {@code sinceTime} 语义是「该时刻之后」且边界那行会**重复来一次**，
     * 所以不滤的话每轮都会多出一行"上一轮的尾巴"。
     *
     * <p>⚠️ 批内每个容器都用**同一个** {@code floor}（本轮的入参游标）去比，而不是用"已经涨上去的"
     * 那个最大值 —— 否则容器 A 抢先把游标推高了，容器 B 在中间时刻产生的行就会被静默丢掉。
     * 返回的游标才是本轮见过的**最大**时间戳。
     *
     * <p>⚠️ 已知的理论损失：容器是**串行**抓的，A 抓完到 B 抓完之间 A 新产生的行，时间戳落在
     * 「本轮 max 之内」→ 下一轮会被当成旧的滤掉。窗口是毫秒级，且只在一个 TaskRun 有**多个
     * step 容器**时才存在（平台渲染出来的节点每个都是单 step，所以现实中不会走到）；
     * 兜底是运行结束那一刻的**整段重取**（归档内容才是权威，见前端）。
     */
    private PipelineRunLogDTO liveLogs(String runName, String nodeName, PipelineRunContext ctx,
                                       int maxBytes, Map<String, String> names, String sinceTime) {
        String floor = sinceTime == null ? "" : sinceTime;
        // 每轮重新读取运行中的步骤，节点筛选在确定是否显示段头之前完成。
        List<PipelineStepRefDTO> steps = k8s.steps(ctx.clusterId(), ctx.tenantId(), ctx.namespace(), runName);
        if (nodeName != null && !nodeName.isBlank()) {
            steps = steps.stream().filter(s -> nodeName.equals(s.nodeName())).toList();
        }
        StringBuilder out = new StringBuilder();
        // null 表示整批还没有时间戳，只有重复边界行时也要保留原游标。
        String cursor = null;
        for (PipelineStepRefDTO step : steps) {
            if (step.podName() == null || step.podName().isBlank()) {
                continue;
            }
            StringBuilder section = new StringBuilder();
            for (String container : step.containers()) {
                // 所有容器从同一时间读取，避免前一个容器的新日志抬高后一个容器的起点。
                String raw = k8s.podLog(ctx.clusterId(), ctx.tenantId(), ctx.namespace(),
                        step.podName(), container, maxBytes, floor.isEmpty() ? null : floor).content();
                // 按容器顺序追加新行，只把更新后的最大时间戳用于下一轮请求。
                cursor = appendContainerLogs(section, raw, floor, cursor);
            }
            if (!section.isEmpty()) {
                // 多节点视图只给本轮有内容的步骤加段头。
                out.append(header(names, step.nodeName(), steps.size() > 1)).append(section);
            }
        }
        if (cursor != null) {
            return new PipelineRunLogDTO(out.toString(), cursor, true);
        }
        // 集群侧没给时间戳（k8s-server 没重建 / 老版本）→ 增量没法成立。
        // 这时**必须退回整段**，否则调用方按增量追加会把同一份日志一遍遍接上去。
        if (floor.isEmpty()) {
            return PipelineRunLogDTO.whole(out.toString());   // 本轮本来就是全量
        }
        // 增量请求拿不到时间戳时清空游标重读全量，提示调用方替换已有日志。
        return PipelineRunLogDTO.whole(
                liveLogs(runName, nodeName, ctx, maxBytes, names, null).text());
    }

    /** 只用本轮入参去重，返回已见的最大游标。整批都没有时间戳时返回 null。 */
    private static String appendContainerLogs(StringBuilder section, String raw, String floor, String cursor) {
        for (String line : raw.split("\n", -1)) {
            if (line.isEmpty()) {
                continue;
            }
            // 只剥离可识别的时间戳前缀，普通文本原样输出。
            String[] parts = splitLogLine(line);
            String timestamp = parts[0];
            if (timestamp.isEmpty()) {
                section.append(line).append('\n');
                continue;
            }
            if (cursor == null) {
                cursor = floor;
            }
            // 小数秒精度可能不同，补齐后再排除已返回的边界行。
            String normalized = normTs(timestamp);
            if (!floor.isEmpty() && normalized.compareTo(normTs(floor)) <= 0) {
                continue;
            }
            section.append(parts[1]).append('\n');
            if (cursor.isEmpty() || normalized.compareTo(normTs(cursor)) > 0) {
                cursor = timestamp;
            }
        }
        return cursor;
    }

    /**
     * 一行 {@code <RFC3339Nano>\t<内容>} → {@code [时间戳, 内容]}；没有前缀则时间戳为空串。
     *
     * <p>kubelet 用的分隔符是**制表符**；但中间隔着 k8s-server 与网关的转发，可能被规整成空格，
     * 所以两种空白都认。**只认 UTC 的 {@code Z}** —— 认 {@code +08:00} 的话，应用自己打在行首的
     * 时间戳会被当成 k8s 的剥掉。
     *
     * <p>⚠️ 刻意**不**用「找第一个制表符」那种写法：内容里本来就有制表符的行（不只是日志，
     * 比如 {@code ls -l} 的输出）会被从中间劈开，前半个当时间戳、后半个当内容。
     */
    static String[] splitLogLine(String line) {
        Matcher m = TS_PREFIX.matcher(line);
        if (m.find()) {
            return new String[]{m.group(1), line.substring(m.end())};
        }
        return new String[]{"", line};
    }

    /**
     * 小数秒补到固定 9 位，让同一来源的时间戳能**按字典序**比较。
     *
     * <p>⚠️ 直接比字符串是不对的：{@code …:00.5Z} 与 {@code …:00.45Z} 按字符串比会得出前者更小，
     * 而按时间比它更大。补零之后就一致了。
     */
    static String normTs(String ts) {
        Matcher m = TS_PREFIX_FULL.matcher(ts);
        if (!m.matches()) {
            return ts;
        }
        String frac = ((m.group(2) == null ? "" : m.group(2).substring(1)) + "000000000");
        return m.group(1) + "." + frac.substring(0, 9) + (m.group(3) == null ? "" : m.group(3));
    }

    /**
     * 「全部」视图里每一段的段头。**只在拼多个节点时才加**（只看一个节点时加段头是噪声）。
     *
     * <p>⚠️ 段头用**名字**（用户起的那个），过滤与归档键仍然全按 id。
     */
    private static String header(Map<String, String> names, String nodeName, boolean multi) {
        if (!multi) {
            return "";
        }
        String name = names.get(nodeName);
        return "===== " + (name == null || name.isBlank() ? nodeName : name.trim()) + " =====\n";
    }

    /**
     * 画布上的 {@code 节点 id → 显示名}（用户起的那个名字）。
     *
     * <p>只给**段头**这类给人看的地方用：id 是 Tekton 的 task 名，读它的人得先知道
     * 那条流水线长什么样；名字是用户自己起的，一眼就知道这段在跑什么。
     *
     * <p>没起名的节点不在 map 里（调用方退回显示 id）；老运行没留画布 → 空 map → 段头全是 id。
     */
    private static Map<String, String> displayNames(String canvasJson) {
        if (canvasJson == null || canvasJson.isBlank()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        try {
            JsonNode nodes = JSON.readTree(canvasJson).path("nodes");
            if (!nodes.isArray()) {
                return Map.of();
            }
            for (JsonNode node : nodes) {
                String id = node.path("id").asString(null);
                String name = node.path("name").asString(null);
                if (id != null && !id.isBlank() && name != null && !name.isBlank()) {
                    out.put(id, name.trim());
                }
            }
        } catch (Exception e) {
            // 画布解析不了不该让日志看不成 —— 段头退回 id
            log.debug("解析画布取显示名失败（段头退回 id），异常类型={}", e.getClass().getSimpleName());
        }
        return out;
    }

    /** 读取指定的流水线运行记录。 */
    public PlatformPipelineRun get(String runName) {
        return requireRun(runName);
    }

    // ---- 内部 ----

    /**
     * 取一行运行 + 校验归属。**本类里每个按 run 名进来的口子都必须过这里。**
     *
     * <p>⚠️ 边界用**库里那行**的 cluster/namespace，不是请求里的 —— run 名是调用方给的，
     * 不带边界；拿它直接查库就等于「知道名字就能读（甚至取消）别人的运行」。
     */
    private PlatformPipelineRun requireRun(String runName) {
        PlatformPipelineRun row = runMapper.selectByRunName(runName);
        if (row == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST,
                    "运行不存在：" + runName);
        }
        access.assertAccessible(row.getClusterId(), row.getNamespace());
        return row;
    }


    /**
     * 解析画布引用到的每一条连接。**明确拒绝，绝不静默降级成"匿名去拉"**（spec §5.3）。
     *
     * <p>画布是平台自己的数据（`{nodes:[{id,type,config}]}`），不是 Tekton 的结构 ——
     * 所以在这里读懂它是合适的，与「不碰 fabric8」那条边界无关。
     *
     * @param callerTenantId <b>调用者</b>的租户帽（{@code auth.hatTenantId()}），**不是**
     *     {@code ctx.tenantId()}。后者是「这次以哪个租户身份操作 K8s」，代管轨下它是请求里带的
     *     目标租户，拿它判凭据可见性会和另外两处打架：下拉（{@code /pipeline/registry-connections}）
     *     与预览都用调用者身份，于是管理员能选中 `Harbor platform@…` 却在运行期被判未授权
     *     （2026-10-29 实报：平台自己那条 `platform-system` 流水线跑不起来）。
     *     租户自己跑时两者本来就相等，改判据不影响租户边界。
     */
    private List<PipelineConnectionRef> resolveConnections(
            String canvasJson, String callerTenantId) {
        List<PipelineConnectionRef> out = new ArrayList<>();
        for (PipelineCanvasRefs.Ref ref : PipelineCanvasRefs.scan(canvasJson)) {
            out.add(credentials.resolveForPipeline(ref.id(), ref.expectedType(), callerTenantId));
        }
        return out;
    }

    /**
     * 触发前预览源码：把画布按**与触发完全相同的规则**裁剪（屏蔽闭包）后，逐 git 节点解析
     * 「分支/标签 → 实际 commit」。
     *
     * <p>裁剪规则只有一份（{@link PipelineCanvasMask}）：预览给人看的节点集合，必须就是
     * 这次触发真会跑的节点集合，否则「看到的不等于跑的」。
     */
    public List<PipelineSourceRefDTO> preview(
            String pipelineId, String canvasJson, List<String> maskedNodeIds) {
        return preview(pipelineId, canvasJson, maskedNodeIds, false);
    }

    /**
     * 同上，{@code withDiff = true} 时额外浅取提交对象并算**文件级变更**（用户点「查看变更」）。
     *
     * <p>⚠️ 这一档要下载整棵快照，慢且吃带宽 —— 只在用户主动要的时候走；
     * 打开对话框与触发落库都走 {@code false} 那一档。
     */
    public List<PipelineSourceRefDTO> preview(
            String pipelineId, String canvasJson, List<String> maskedNodeIds, boolean withDiff) {
        return preview(pipelineId, canvasJson, maskedNodeIds, withDiff, null);
    }

    /** 查询已保存 Git 节点的远程分支和标签。 */
    public SourcePreviewService.RemoteRefs refs(String canvasJson, String nodeId) {
        // 在登录租户的凭据范围内查询指定 Git 节点的远程分支和标签。
        return sourcePreview.refs(canvasJson, nodeId, auth.hatTenantId());
    }

    /**
     * 预览流水线运行配置。
     *
     * @param pipelineId 流水线标识
     * @param canvasJson 屏蔽节点和应用构建参数之前的画布 JSON
     * @param maskedNodeIds 要屏蔽的节点标识，连同其下游一起排除，为空时保留全部节点
     * @param withDiff 是否额外获取提交信息并计算文件变更清单
     * @param parameters 预览时应用的构建参数，可为空
     */
    public List<PipelineSourceRefDTO> preview(String pipelineId, String canvasJson,
            List<String> maskedNodeIds, boolean withDiff, PipelineRunParameters parameters) {
        // 将屏蔽节点和受影响的下游一并排除，保持预览和实际运行范围一致。
        Set<String> masked = PipelineCanvasMask.maskedClosure(canvasJson,
                maskedNodeIds == null ? List.of() : maskedNodeIds);
        if (parameters != null) {
            canvasJson = parameters.apply(canvasJson, masked, true);
        }
        // 先从全量节点中去掉屏蔽集合，再裁剪连线，生成本次需要解析源码的画布。
        String toRun = PipelineCanvasMask.trim(canvasJson, allBut(canvasJson, masked), null);
        // 只为保留的节点查询源码信息，是否展开变更明细由调用方指定。
        return sourcePreview.preview(pipelineId, toRun, auth.hatTenantId(), withDiff);
    }

    /**
     * 一次**历史运行**的变更清单：按落库的 sha/baseSha 现算（清单不落库，见设计文档 §4）。
     *
     * <p>输入全部来自那条运行自己的记录 —— {@code source_json} 给 sha/基线/repo，
     * {@code canvas_json} 给连接 id（凭据引用不放进源码元数据里，那是两回事）。
     * 所以今天流水线改了、连接删了，都不会改变「当年那次跑了什么」的答案。
     */
    public PipelineSourceRefDTO diff(String runName, String nodeId) {
        PlatformPipelineRun run = get(runName);
        JsonNode src = sourceEntryOf(run.getSourceJson(), nodeId);
        String sha = src == null ? null : src.path("sha").asString(null);
        if (sha == null || sha.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "这次运行没有为这个节点记录 commit（本能力上线前的运行，或当时没解析成功）");
        }
        SourcePreviewService.DiffTarget target = new SourcePreviewService.DiffTarget(
                nodeId,
                src.path("repo").asString(""),
                src.path("revision").asString(""),
                connectionIdOf(run.getCanvasJson(), nodeId),
                src.path("kind").asString("pinned"),
                sha,
                src.path("baseSha").asString(null),
                src.path("baseKind").asString("none"),
                src.path("baseRunName").asString(null));
        // 用本次登录身份校验连接，按历史运行保存的提交和基线重新计算差异。
        return sourcePreview.diff(target, auth.hatTenantId());
    }

    /**
     * 历史运行里**某个文件**的补丁正文（变更清单点开一行时才走这里）。
     *
     * <p>输入与 {@link #diff} 完全相同，只是把「整份清单」换成「这一个文件的补丁」。
     */
    public PipelineFilePatchDTO filePatchOfRun(String runName, String nodeId, String path) {
        PlatformPipelineRun run = get(runName);
        JsonNode src = sourceEntryOf(run.getSourceJson(), nodeId);
        String sha = src == null ? null : src.path("sha").asString(null);
        if (sha == null || sha.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "这次运行没有为这个节点记录 commit（本能力上线前的运行，或当时没解析成功）");
        }
        // 从运行快照取仓库与提交，从当时的画布取连接标识，再按当前身份读取文件补丁。
        return sourcePreview.patch(src.path("repo").asString(""),
                connectionIdOf(run.getCanvasJson(), nodeId), sha,
                src.path("baseSha").asString(null), path, auth.hatTenantId());
    }

    /**
     * 读取触发前预览中指定文件的补丁。两次提交仅用于展示差异，实际运行的固定版本由触发请求决定。
     *
     * @param canvasJson 用于定位 Git 节点及其连接的画布 JSON
     * @param nodeId 待查看变更的 Git 节点标识
     * @param sha 预览时解析出的目标提交 SHA
     * @param baseSha 文件差异的基线提交 SHA
     * @param path 仓库内待查看补丁的文件路径
     */
    public PipelineFilePatchDTO filePatchOfPreview(String canvasJson, String nodeId,
                                                   String sha, String baseSha, String path) {
        for (SourcePreviewService.GitNode node : sourcePreview.gitNodes(canvasJson)) {
            if (nodeId.equals(node.nodeId())) {
                // 预览使用画布节点自己的仓库和连接，提交参数只用于查看本次文件差异。
                return sourcePreview.patch(node.repo(), node.connectionId(), sha, baseSha, path,
                        auth.hatTenantId());
            }
        }
        throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                "画布上没有这个 git 节点：" + nodeId);
    }

    /** {@code source_json} 里某节点的那条记录；找不到/解析不了回 null。 */
    private static JsonNode sourceEntryOf(String sourceJson, String nodeId) {
        if (sourceJson == null || sourceJson.isBlank()) {
            return null;
        }
        try {
            JsonNode arr = JSON.readTree(sourceJson);
            if (!arr.isArray()) {
                return null;
            }
            for (JsonNode n : arr) {
                if (nodeId.equals(n.path("nodeId").asString(null))) {
                    return n;
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    /** 运行那张画布上某个 git 节点引用的连接 id；没有则空串（匿名拉取）。 */
    private String connectionIdOf(String canvasJson, String nodeId) {
        for (SourcePreviewService.GitNode node : sourcePreview.gitNodes(canvasJson)) {
            if (nodeId.equals(node.nodeId())) {
                return node.connectionId();
            }
        }
        return "";
    }

    /**
     * 钉住的提交：**形状不对就拒**；不在本次画布里的节点（被屏蔽）忽略。
     *
     * <p>为什么不拒绝「未知节点」：屏蔽是触发框里的交互，前端会把预览到的所有 git 节点连同 pin
     * 一起提交，被屏蔽的那个自然不在子画布里 —— 那不是错误。而 sha 形状不对是**客户端算错了**，
     * 静默丢掉会让用户以为「钉住生效了」，所以直接拒。
     */
    private Map<String, String> sanitizePins(String canvasJson, Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Set<String> gitNodes = new LinkedHashSet<>();
        for (SourcePreviewService.GitNode node : sourcePreview.gitNodes(canvasJson)) {
            gitNodes.add(node.nodeId());
        }
        Map<String, String> out = new LinkedHashMap<>();
        raw.forEach((nodeId, sha) -> {
            if (sha == null || sha.isBlank()) {
                return;
            }
            if (!SourcePreviewService.isFullSha(sha)) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                        "钉住的提交 sha 不合法（需要完整的 40 位十六进制）：" + nodeId);
            }
            if (gitNodes.contains(nodeId)) {
                out.put(nodeId, sha.trim().toLowerCase());
            }
        });
        return out;
    }

    /** 从 {@code source_json} 还原「节点 id → sha」（重试沿用时用）。解析不了就当没有。 */
    static Map<String, String> pinsOf(String sourceJson) {
        if (sourceJson == null || sourceJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode arr = JSON.readTree(sourceJson);
            if (!arr.isArray()) {
                return Map.of();
            }
            Map<String, String> out = new LinkedHashMap<>();
            for (JsonNode n : arr) {
                String nodeId = n.path("nodeId").asString(null);
                String sha = n.path("sha").asString(null);
                if (nodeId != null && sha != null && !sha.isBlank()) {
                    out.put(nodeId, sha);
                }
            }
            return out;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /**
     * {@code 流水线名-yyyyMMddHHmmss-4位随机}。
     *
     * <p>⚠️ 时间戳 + 随机后缀是**必须的**：`platform_pipeline_run.run_name` 的唯一索引是
     * **全局**的（不按 cluster/namespace 分组），只用流水线名会在第二次运行时就撞上。
     * 同时它还得是合法的 K8s 对象名（小写字母/数字/连字符）。
     */
    private static String generateRunName(String pipelineName) {
        StringBuilder suffix = new StringBuilder(4);
        for (int i = 0; i < 4; i++) {
            suffix.append(ALNUM.charAt(RANDOM.nextInt(ALNUM.length())));
        }
        return pipelineName + "-" + LocalDateTime.now().format(STAMP) + "-" + suffix;
    }

    /** 只为测试/排查暴露：画布引用扫描用到的 key（真正的定义在 {@link PipelineCanvasRefs}）。 */
    static List<String> connectionKeys() {
        return new ArrayList<>(PipelineCanvasRefs.CONNECTION_KEYS);
    }
}

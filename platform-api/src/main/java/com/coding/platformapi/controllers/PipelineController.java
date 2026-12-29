package com.coding.platformapi.controllers;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.dto.PipelineDTO;
import com.coding.common.models.k8s.dto.PipelineRunDTO;
import com.coding.common.models.page.PageResult;
import com.coding.common.models.pipeline.PipelineCanvasRequest;
import com.coding.common.models.pipeline.PipelineRunListRequest;
import com.coding.common.models.pipeline.PipelineRunLogDTO;
import com.coding.common.models.pipeline.PipelineRetryPlanDTO;
import com.coding.common.models.pipeline.PipelineRetryWorkspacesDTO;
import com.coding.common.models.pipeline.PipelineStepRefDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.platformapi.models.PipelineFilePatchDTO;
import com.coding.platformapi.models.PipelineRunContext;
import com.coding.platformapi.models.PipelineSourceRefDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.services.CredentialService;
import com.coding.platformapi.services.PipelineCapabilityService;
import com.coding.platformapi.services.PipelineRunService;
import com.coding.platformapi.services.PipelineRunParameters;
import com.coding.platformapi.services.SourcePreviewService;
import com.coding.platformapi.services.PipelineService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * 流水线定义（租户域）。本层只做 HTTP 绑定与 {@link ResponseData} 包装；
 * 业务在 {@link PipelineService}（分层约定见 docs/development/backend-layering.md）。
 *
 * <p>权限行见 {@code V2026_10_15_1__pipeline.sql}：list / get / node-types / preview
 * → {@code tenant:pipeline:read}；create / update / delete → {@code tenant:pipeline:manage}。
 * <b>每个端点的路径必须与那批权限行逐字一致</b>，否则启动期交叉校验拒启（fail-closed）。
 *
 * <p>⚠️ <b>node-types 与 preview 是透传</b>（spec §7 的改定块）：渲染与节点元数据都在 k8s-server，
 * 本服务的这两个端点只是把它转发出去。**前端看到的形状不变** —— 路径、入参、出参都一样，
 * 变的只是"谁算的"。
 *
 * <p><b>审计只标写操作</b>：list / get / node-types / preview 是纯读，不标（spec §8）。
 * 触发与取消（{@code /run}、{@code /run/cancel}）也标 —— 它们是「让集群跑代码」的路径，
 * 由运行服务那一批端点承载。
 */
@Tag(name = "流水线", description = "租户域：流水线定义（画布）、运行历史与日志")
@RestController
@RequestMapping("/pipeline")
public class PipelineController {

    private final PipelineService pipelineService;

    /** 只被 /git-connections 用 —— 那条读的是凭据表，不是流水线表。 */
    private final CredentialService credentialService;

    private final PipelineRunService runService;

    private final AuthContext auth;

    /** 单步日志上限（与归档那一侧同一份配置）—— 在线看日志也照它截断，免得一屏拉出几百 MB */
    private final int maxLogBytes;

    public PipelineController(PipelineService pipelineService,
                              CredentialService credentialService,
                              PipelineRunService runService,
                              AuthContext auth,
                              @Value("${platform.pipeline.log.max-bytes:1048576}") int maxLogBytes) {
        this.pipelineService = pipelineService;
        this.credentialService = credentialService;
        this.runService = runService;
        this.auth = auth;
        this.maxLogBytes = maxLogBytes;
    }

    /**
     * 流水线列表。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 PipelineDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "流水线列表", description = "按可见的集群和命名空间返回流水线、上次构建分支和各阶段任务数量。"
            + "activityOnly=true 时仅返回有活动的流水线 ID、上次构建分支和活动统计。")
    public ResponseData<List<PipelineDTO>> list(@RequestBody PipelineDTO query) {
        return new ResponseData<>(pipelineService.list(query));
    }

    /**
     * 流水线详情（含画布 JSON）。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PipelineDTO
     */
    @PostMapping("/get")
    @Operation(summary = "流水线详情（含画布 JSON）")
    public ResponseData<PipelineDTO> get(@RequestBody PipelineDTO request) {
        return new ResponseData<>(pipelineService.get(request.getId()));
    }

    /**
     * 内置节点类型与表单 schema。
     *
     * @return 统一响应，数据类型为 JsonNode
     */
    @PostMapping("/node-types")
    @Operation(summary = "内置节点类型与表单 schema",
            description = "**透传 k8s-server** —— 前端据此渲染属性面板，加字段不用改前端")
    public ResponseData<JsonNode> nodeTypes() {
        return new ResponseData<>(pipelineService.nodeTypes());
    }

    /**
     * 把画布渲染成 Tekton YAML（预览）。
     *
     * @param request 请求参数
     * @return 接口返回的文本及响应状态
     */
    @PostMapping("/preview")
    @Operation(summary = "把画布渲染成 Tekton YAML（预览）",
            description = "**透传 k8s-server**。带环 / 未知节点类型会在这里被拒 —— 与保存时同一个入口")
    public ResponseData<String> preview(@RequestBody PipelineCanvasRequest request) {
        return new ResponseData<>(pipelineService.preview(request.canvasJson()));
    }

    /**
     * 这个集群能不能跑 CI。**页面级门控的唯一判据**（spec §9）。
     *
     * <p>不可用时回一句原因，前端在页面顶部显示并把「运行」按下去 ——
     * 而不是让用户配完一条流水线、点运行，才收一个 500。
     */
    @PostMapping("/capability")
    @Operation(summary = "这个集群能不能跑 CI（外加构建缓存的状态）",
            description = "Tekton 与可动态供应的 StorageClass 缺一不可；不可用时带原因。"
                    + "带了命名空间时顺带回构建缓存的状态 —— 它是命名空间级的资源状态，"
                    + "边界由 k8s-server 的分配表校验兜住；问不了就不回那一段")
    public ResponseData<PipelineCapabilityService.Capability> capability(@RequestBody PipelineDTO request) {
        // 以令牌租户优先确定查询范围，再检查指定集群和命名空间的流水线能力。
        return new ResponseData<>(pipelineService.capability(request.getClusterId(),
                auth.effectiveTenantId(request.getTenantId()), request.getNamespace()));
    }

    /**
     * 清掉这个命名空间的**构建缓存**（删那块长期卷，下次运行自动重建）。
     *
     * <p>放在流水线域：缓存卷是构建用的东西，与流水线定义/运行同属一个功能面。
     * 权限沿用 {@code tenant:pipeline:manage}（能改流水线的人才该能清缓存）。
     */
    @PostMapping("/cache/clear")
    @Operation(summary = "清掉这个命名空间的构建缓存（删卷，下次运行自动重建）",
            description = "删的是那块卷而不是里面的文件；有运行正在用它时删不掉（会让它抛错，不是假装成功）")
    @Auditable(action = AuditAction.PIPELINE_CACHE_CLEAR, target = "#request.namespace")
    public ResponseData<Void> clearCache(@RequestBody PipelineDTO request) {
        // 清理缓存时使用生效租户限定目标命名空间，不能只按集群执行。
        pipelineService.clearCache(request.getClusterId(),
                auth.effectiveTenantId(request.getTenantId()), request.getNamespace());
        return new ResponseData<>();
    }

    /**
     * 可以在流水线的 git / 推送节点里引用的连接（**窄投影**）。
     *
     * <p>⚠️ 不复用 {@code /credential/list}：那个端点要 {@code platform:credential:read}，
     * 租户一进就 403。这里只回 id/name/endpoint —— 与 S3.1 的 {@code /registry/connections} 同一形状。
     *
     * <p>⚠️ 本端点**直接问 {@link CredentialService}**，不经 {@code PipelineService}：
     * 读的是 {@code platform_credential}，为了一个透传让流水线服务依赖凭据模块不划算。
     */
    @PostMapping("/git-connections")
    @Operation(summary = "可在流水线里使用的 git 连接（窄投影：只回 id/name/endpoint）",
            description = "只含被管理员勾了「允许在流水线里使用」且已启用的连接")
    public ResponseData<List<CredentialService.ConnectionView>> gitConnections() {
        // 仅查询登录身份可供流水线使用的 Git 连接，排除未授权给流水线的凭据。
        return new ResponseData<>(credentialService.pipelineUsableConnections("GIT", auth.hatTenantId()));
    }

    /**
     * 新建流水线。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PipelineDTO
     */
    @PostMapping("/create")
    @Operation(summary = "新建流水线", description = "保存前先让 k8s-server 渲染一次：带环的画布当场拒掉")
    @Auditable(action = AuditAction.PIPELINE_CREATE, target = "#request.name")
    public ResponseData<PipelineDTO> create(@RequestBody PipelineDTO request) {
        return new ResponseData<>(pipelineService.create(request));
    }

    /**
     * 更新流水线。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PipelineDTO
     */
    @PostMapping("/update")
    @Operation(summary = "更新流水线", description = "归属（cluster/namespace）不可改 —— 取库里存的那一份")
    @Auditable(action = AuditAction.PIPELINE_UPDATE, target = "#request.id")
    public ResponseData<PipelineDTO> update(@RequestBody PipelineDTO request) {
        return new ResponseData<>(pipelineService.update(request));
    }

    /**
     * 删除流水线。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/delete")
    @Operation(summary = "删除流水线", description = "硬删除。运行记录与日志**不跟着删** —— 那是历史")
    @Auditable(action = AuditAction.PIPELINE_DELETE, target = "#request.id")
    public ResponseData<Void> delete(@RequestBody PipelineDTO request) {
        pipelineService.delete(request.getId());
        return new ResponseData<>();
    }

    // ---- 运行 ----

    /**
     * 可以在流水线的**镜像节点**里引用的连接（同样的窄投影，只是排除 git）。
     *
     * <p>⚠️ 少了它，租户只能手打连接 id —— 而他们看不到凭据页（那个要 platform:credential:read），
     * 于是「构建并推送镜像」这个节点在界面上根本配不出来。
     */
    @PostMapping("/registry-connections")
    @Operation(summary = "可在流水线里使用的镜像仓库连接（含项目名及受管仓库的不可用原因）")
    public ResponseData<List<CredentialService.ConnectionView>> registryConnections() {
        // 以调用者的租户身份筛选可用于流水线的镜像仓库连接。
        return new ResponseData<>(credentialService.pipelineUsableRegistryConnections(auth.hatTenantId()));
    }

    /**
     * 触发一次的入参。
     *
     * <p>字段名保持 {@code id}（审计 target 与前端都在用）；{@code maskedNodeIds} 空/缺省 = 不屏蔽。
     *
     * @param id 流水线标识
     * @param tenantId 租户标识
     * @param maskedNodeIds 屏蔽的节点标识列表
     * @param pinnedShas 预览时看到的 commit（画布节点 id → 完整 sha）。给了就**钉住**：
     *                   这次运行按这些 sha 构建，取不到就失败，不会悄悄换成仓库 tip。
     * @param parameters 本次运行参数
     */
    @Schema(description = "流水线运行触发请求")
    public record RunRequest(
            @Schema(description = "流水线标识") String id,
            @Schema(description = "租户标识") String tenantId,
            @Schema(description = "屏蔽的节点标识列表") List<String> maskedNodeIds,
            @Schema(description = "预览时看到的 commit（画布节点 id → 完整 sha）") Map<String, String> pinnedShas,
            @Schema(description = "本次运行参数") PipelineRunParameters parameters) {

        /** 老客户端（不带 pin）的兼容形态。 */
        public RunRequest(String id, String tenantId, List<String> maskedNodeIds) {
            this(id, tenantId, maskedNodeIds, null, null);
        }
    }

    /**
     * 触发一次运行。
     *
     * @param request 请求参数
     * @return 接口返回的文本及响应状态
     */
    @PostMapping("/run")
    @Operation(summary = "触发一次运行",
            description = "先生成 run 名并落库、再创建集群对象（幂等键从源头就有）。"
                    + "`maskedNodeIds` 里的节点**连同其全部下游**本次不执行；"
                    + "`pinnedShas` 给了就把预览到的 commit 钉进本次运行（取不到即失败）；"
                    + "画布引用的每条连接都必须已授权，否则当场拒（**不静默降级成匿名**）")
    @Auditable(action = AuditAction.PIPELINE_RUN, target = "#request.id")
    public ResponseData<String> run(@RequestBody RunRequest request) {
        PipelineDTO pipeline = pipelineService.get(request.id());   // 顺带校验归属
        // 集群和命名空间来自已校验的流水线，租户按当前身份确定，未选择屏蔽节点时传空列表。
        return new ResponseData<>(runService.run(pipeline, currentUser(),
                new PipelineRunContext(pipeline.getClusterId(), pipeline.getNamespace(),
                        auth.effectiveTenantId(request.tenantId())),
                request.maskedNodeIds() == null ? List.of() : request.maskedNodeIds(),
                request.pinnedShas(), request.parameters()));
    }

    /**
     * 定位流水线节点及其租户的引用查询请求。
     *
     * @param id 流水线标识
     * @param nodeId 节点标识
     * @param tenantId 租户标识
     */
    @Schema(description = "流水线源码节点的远程引用查询条件")
    public record RefsRequest(
            @Schema(description = "流水线标识") String id,
            @Schema(description = "节点标识") String nodeId,
            @Schema(description = "租户标识") String tenantId) { }

    /**
     * 查询已保存 Git 节点的远程分支和标签。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 SourcePreviewService.RemoteRefs
     */
    @PostMapping("/run/refs")
    @Operation(summary = "查询已保存 Git 节点的远程分支和标签")
    @Auditable(action = AuditAction.PIPELINE_PREVIEW_SOURCE, target = "#request.id")
    public ResponseData<SourcePreviewService.RemoteRefs> refs(@RequestBody RefsRequest request) {
        PipelineDTO pipeline = pipelineService.get(request.id());
        return new ResponseData<>(runService.refs(pipeline.getCanvasJson(), request.nodeId()));
    }

    /**
     * 触发前预览源码：每个 git 节点会拉到哪个 commit、相对上次成功运行是不是新的。
     *
     * <p>裁剪规则与触发**完全一致**（屏蔽闭包在服务端再展开一次，不信任前端）。
     * 解析失败不是错误 —— 每个节点各自带 {@code error}，运行照旧可走。
     *
     * @param id 流水线标识
     * @param tenantId 租户标识
     * @param maskedNodeIds 屏蔽的节点标识列表
     * @param withDiff 用户点了「查看变更」：浅取提交对象并算**文件级变更**（慢，会下载整棵快照）。
     *                 打开对话框时是 false —— 只 ls-remote，不下载对象
     * @param parameters 本次运行参数
     */
    @Schema(description = "流水线运行前的源码版本及变更预览请求")
    public record PreviewRequest(
            @Schema(description = "流水线标识") String id,
            @Schema(description = "租户标识") String tenantId,
            @Schema(description = "屏蔽的节点标识列表") List<String> maskedNodeIds,
            @Schema(description = "用户点了「查看变更」：浅取提交对象并算文件级变更（慢，会下载整棵快照）") Boolean withDiff,
            @Schema(description = "本次运行参数") PipelineRunParameters parameters) {
    }

    /**
     * 触发前预览源码（分支/标签对应的 commit，可选文件级变更）。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 PipelineSourceRefDTO 列表
     */
    @PostMapping("/run/preview")
    @Operation(summary = "触发前预览源码（分支/标签对应的 commit，可选文件级变更）",
            description = "复用触发那条连接授权与裁剪规则；仓库不可达/分支不存在时该节点带 error，不影响运行。"
                    + "`withDiff` 会浅取提交对象算变更清单（慢，只该由用户主动触发）")
    @Auditable(action = AuditAction.PIPELINE_PREVIEW_SOURCE, target = "#request.id")
    public ResponseData<List<PipelineSourceRefDTO>> previewRun(
            @RequestBody PreviewRequest request) {
        PipelineDTO pipeline = pipelineService.get(request.id());   // 顺带校验归属
        return new ResponseData<>(runService.preview(pipeline.getId(), pipeline.getCanvasJson(),
                request.maskedNodeIds(), Boolean.TRUE.equals(request.withDiff()), request.parameters()));
    }

    /**
     * 一次**历史运行**的变更清单（按落库的 sha/baseSha 现算）。
     *
     * <p>与 {@code /run/preview} 的区别：那个回答「这次**将要**构建什么」，这个回答
     * 「那次**已经**构建了什么、改了什么」—— 输入全部来自那条运行自己的记录。
     *
     * @param runName 流水线运行名称
     * @param nodeId 节点标识
     * @param tenantId 租户标识
     */
    @Schema(description = "查询历史运行中指定节点的源码变更清单")
    public record RunDiffRequest(
            @Schema(description = "流水线运行名称") String runName,
            @Schema(description = "节点标识") String nodeId,
            @Schema(description = "租户标识") String tenantId) {
    }

    /**
     * 一次历史运行的变更文件清单。
     *
     * @param request 请求参数
     * @return 流水线 git 节点的源码信息（预览与运行详情共用）
     */
    @PostMapping("/run/diff")
    @Operation(summary = "一次历史运行的变更文件清单",
            description = "按运行行里记录的 sha/baseSha 现算（清单不落库）；"
                    + "凭据已删/仓库不可达时回 warning，不影响运行详情其它信息")
    @Auditable(action = AuditAction.PIPELINE_PREVIEW_SOURCE, target = "#request.runName")
    public ResponseData<PipelineSourceRefDTO> runDiff(
            @RequestBody RunDiffRequest request) {
        return new ResponseData<>(runService.diff(request.runName(), request.nodeId()));
    }

    /**
     * 变更清单里**某个文件**的补丁正文。
     *
     * <p>两种来源走同一个端点：
     * <ul>
     *   <li>{@code runName} —— 历史运行：sha/baseSha 从运行行读；</li>
     *   <li>{@code pipelineId} —— 触发前预览：sha/baseSha 由请求带回（**只用于取补丁展示**，
     *       不参与执行决策；真正钉住的是触发请求里的 {@code pinnedShas}）。</li>
     * </ul>
     * 补丁可能很大，所以**不跟着清单一起返回** —— 点开哪个取哪个。
     *
     * @param runName 流水线运行名称
     * @param pipelineId 流水线标识
     * @param nodeId 节点标识
     * @param path 仓库内文件路径
     * @param sha 目标提交哈希
     * @param baseSha 对比基准提交哈希
     * @param tenantId 租户标识
     */
    @Schema(description = "查询两个提交之间指定文件的差异")
    public record FilePatchRequest(
            @Schema(description = "流水线运行名称") String runName,
            @Schema(description = "流水线标识") String pipelineId,
            @Schema(description = "节点标识") String nodeId,
            @Schema(description = "仓库内文件路径") String path,
            @Schema(description = "目标提交哈希") String sha,
            @Schema(description = "对比基准提交哈希") String baseSha,
            @Schema(description = "租户标识") String tenantId) {
    }

    /**
     * 变更文件的补丁正文（unified diff）。
     *
     * @param request 请求参数
     * @return 单个文件的补丁正文
     */
    @PostMapping("/run/diff/file")
    @Operation(summary = "变更文件的补丁正文（unified diff）",
            description = "runName=历史运行，pipelineId=触发前预览。超长截断/二进制都会明确标出来")
    @Auditable(action = AuditAction.PIPELINE_PREVIEW_SOURCE, target = "#request.nodeId")
    public ResponseData<PipelineFilePatchDTO> filePatch(@RequestBody FilePatchRequest request) {
        if (request.runName() != null && !request.runName().isBlank()) {
            return new ResponseData<>(runService.filePatchOfRun(
                    request.runName(), request.nodeId(), request.path()));
        }
        PipelineDTO pipeline = pipelineService.get(request.pipelineId());   // 顺带校验归属
        return new ResponseData<>(runService.filePatchOfPreview(pipeline.getCanvasJson(),
                request.nodeId(), request.sha(), request.baseSha(), request.path()));
    }

    /**
     * 从断点继续的入参。
     *
     * @param runName 流水线运行名称
     * @param nodeId 节点标识
     * @param tenantId 租户标识
     */
    @Schema(description = "从指定节点继续执行流水线的重试请求")
    public record RetryRequest(
            @Schema(description = "流水线运行名称") String runName,
            @Schema(description = "节点标识") String nodeId,
            @Schema(description = "租户标识") String tenantId) {
    }

    /**
     * 重试计划的入参（只读）。
     *
     * @param runName 流水线运行名称
     * @param tenantId 租户标识
     */
    @Schema(description = "查询流水线运行的重试计划")
    public record RetryPlanRequest(
            @Schema(description = "流水线运行名称") String runName,
            @Schema(description = "租户标识") String tenantId) {
    }

    /**
     * 从断点继续重跑。
     *
     * @param request 请求参数
     * @return 接口返回的文本及响应状态
     */
    @PostMapping("/run/retry")
    @Operation(summary = "从断点继续重跑",
            description = "只能从**断点**开始（自己没成功、且全部上游都成功）；范围 = 所有断点的子树之并，"
                    + "由服务端按连线计算。沿用父运行的工作区，不重新克隆/构建已成功的部分")
    @Auditable(action = AuditAction.PIPELINE_RUN, target = "#request.runName")
    public ResponseData<String> retryRun(@RequestBody RetryRequest request) {
        PlatformPipelineRun run = runService.get(request.runName());
        // 从父运行恢复集群和命名空间，结合当前身份确定重试范围和操作人。
        return new ResponseData<>(runService.retry(request.runName(), request.nodeId(), currentUser(),
                contextOf(run, request.tenantId())));
    }

    /**
     * 一次运行的重试计划。
     *
     * @param request 请求参数
     * @return 一次运行的重试计划
     */
    @PostMapping("/run/retry/plan")
    @Operation(summary = "一次运行的重试计划",
            description = "哪些节点能点、点了会跑哪些、每个不可点节点的原因。前端据此决定按钮与确认框")
    public ResponseData<PipelineRetryPlanDTO> retryPlan(@RequestBody RetryPlanRequest request) {
        // 按生效租户校验父运行归属，再计算可供选择的重试断点。
        return new ResponseData<>(runService.retryPlan(request.runName(), auth.effectiveTenantId(request.tenantId())));
    }

    /**
     * 工作区端点的入参（与缓存清理同形）。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param tenantId 租户标识
     */
    @Schema(description = "定位待重试工作区的集群、命名空间与租户")
    public record RetryWorkspacesRequest(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "租户标识") String tenantId) {
    }

    /**
     * 待重试工作区。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PipelineRetryWorkspacesDTO
     */
    @PostMapping("/retry-workspaces")
    @Operation(summary = "待重试工作区",
            description = "本命名空间里保留中的平台工作区 PVC（失败运行留下来的）；给列表页显示数量与占用")
    public ResponseData<PipelineRetryWorkspacesDTO> retryWorkspaces(
            @RequestBody RetryWorkspacesRequest request) {
        // 查询重试工作区时用生效租户限定集群和命名空间的访问范围。
        return new ResponseData<>(runService.retryWorkspaces(request.clusterId(), request.namespace(),
                auth.effectiveTenantId(request.tenantId())));
    }

    /**
     * 清理待重试工作区。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/retry-workspaces/clear")
    @Operation(summary = "清理待重试工作区",
            description = "**不可恢复地**删掉这些卷：之后对应运行不能再从断点继续，只能整条重跑")
    @Auditable(action = AuditAction.PIPELINE_RETRY_WORKSPACE_CLEAR, target = "#request.namespace")
    public ResponseData<Void> clearRetryWorkspaces(@RequestBody RetryWorkspacesRequest request) {
        // 清理与查询使用同一租户范围，清理目标仍限于指定命名空间。
        runService.clearRetryWorkspaces(request.clusterId(), request.namespace(),
                auth.effectiveTenantId(request.tenantId()));
        return new ResponseData<>();
    }

    /**
     * 取消一次运行。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/run/cancel")
    @Operation(summary = "取消一次运行",
            description = "**先抓日志、再取消** —— Tekton 取消时会自己删 Pod，顺序反了那次运行的日志就没了")
    @Auditable(action = AuditAction.PIPELINE_CANCEL, target = "#request.name")
    public ResponseData<Void> cancelRun(@RequestBody PipelineRunDTO request) {
        PlatformPipelineRun run = runService.get(request.getName());
        // 用原运行记录中的集群和命名空间构造取消上下文，租户由本次身份确定。
        runService.cancel(request.getName(), contextOf(run, request.getTenantId()));
        return new ResponseData<>();
    }

    /**
     * 删除已结束的运行，释放最后一次被引用的工作区。
     */
    @PostMapping("/run/delete")
    @Operation(summary = "删掉一条运行记录",
            description = "删除已结束运行的记录与日志，并释放已无其他运行记录引用的工作区。")
    @Auditable(action = AuditAction.PIPELINE_RUN_DELETE, target = "#request.name")
    public ResponseData<Void> deleteRun(@RequestBody PipelineRunDTO request) {
        runService.delete(request.getName());
        return new ResponseData<>();
    }

    /**
     * 运行历史。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PageResult&lt;PlatformPipelineRun&gt
     */
    @PostMapping("/run/list")
    @Operation(summary = "运行历史", description = "**只读库** —— 集群里的对象归档后已经删了。"
            + "带 page/size 走 PageHelper 分页，都不给 = 返回全量（详情页按 id 找 parent 名靠它）")
    public ResponseData<PageResult<PlatformPipelineRun>> runList(@RequestBody PipelineRunListRequest request) {
        PipelineDTO pipeline = pipelineService.get(request.getId());
        // 从已查询的流水线取集群与命名空间，列表上下文只传登录身份自带的租户。
        return new ResponseData<>(runService.list(pipeline.getId(),
                new PipelineRunContext(pipeline.getClusterId(), pipeline.getNamespace(), auth.hatTenantId()),
                request.getPage(), request.getSize()));
    }

    /**
     * 一次运行的详情。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 PlatformPipelineRun
     */
    @PostMapping("/run/get")
    @Operation(summary = "一次运行的详情", description = "含每个节点的状态与耗时；日志另走 /run/logs")
    public ResponseData<PlatformPipelineRun> runGet(@RequestBody PipelineRunDTO request) {
        return new ResponseData<>(runService.get(request.getName()));
    }

    /**
     * 每个节点**现在**的落点 —— 运行详情的 DAG 着色用。
     *
     * <p>⚠️ 还在跑才有：归档之后 TaskRun 与 Pod 都删了，那时的状态在 `run/get` 的
     * `stepsJson` 里（归档那一刻抓的快照）。前端按 run 的状态选一个来源。
     */
    @PostMapping("/run/steps")
    @Operation(summary = "一次运行里每个节点现在的落点（Pod 与容器）",
            description = "还在跑时现抓 k8s-server；已归档返回空 —— 状态看 run/get 的 stepsJson")
    public ResponseData<List<PipelineStepRefDTO>> runSteps(@RequestBody PipelineRunDTO request) {
        PlatformPipelineRun run = runService.get(request.getName());
        // 步骤查询沿用运行记录的集群和命名空间，另按本次身份解析租户。
        return new ResponseData<>(runService.steps(request.getName(), contextOf(run, request.getTenantId())));
    }

    /**
     * 一次运行**渲染出来的 YAML** —— 排查利器（spec §6）。
     *
     * <p>还在跑 → 集群里那个真实对象；已归档 → 归档那一刻抓下来的那一份。
     */
    @PostMapping("/run/yaml")
    @Operation(summary = "一次运行渲染出来的 YAML",
            description = "还在跑抓集群对象；归档后读归档时抓下来的那一份。老运行没留下则回空")
    public ResponseData<String> runYaml(@RequestBody PipelineRunDTO request) {
        PlatformPipelineRun run = runService.get(request.getName());
        // 使用运行记录中的位置读取清单，不能由请求另行指定集群或命名空间。
        return new ResponseData<>(runService.runYaml(request.getName(), contextOf(run, request.getTenantId())));
    }

    /**
     * 看运行日志。**`tenant:pipeline:logs` 的唯一落点** —— 单独成码是因为
     * 日志是容器输出，可能含敏感内容（spec §5.1）。
     *
     * <p>两种数据源，分界线是「归档了没有」：已归档读库（集群对象与 Pod 早删了），
     * 还在跑则现抓（走既有的 Pod 日志通道，不落库也不落缓存）。
     */
    @PostMapping("/run/logs")
    @Operation(summary = "看运行日志",
            description = "已归档读库、还在跑现抓。nodeName 为空则把所有节点拼起来"
                    + "（每段的段头用**节点显示名**，没起名则用 id；⚠️ 但 nodeName 入参给的是 **id**）。"
                    + "⭐ 还在跑时带 `sinceTime`（上一批回的 cursor）就是**增量**：只回新行，"
                    + "游标与 k8s 时间戳前缀都在服务端处理，调用方只管把 text 接上去")
    public ResponseData<PipelineRunLogDTO> runLogs(@RequestBody RunLogsRequest request) {
        PlatformPipelineRun run = runService.get(request.runName());
        // 从运行记录恢复查询范围，服务端限制日志字节数，增量起点使用请求游标。
        return new ResponseData<>(runService.logs(request.runName(), request.nodeName(),
                contextOf(run, request.tenantId()), maxLogBytes, request.sinceTime()));
    }

    /**
     * 日志端点的入参：只看某个节点时给 nodeName。
     *
     * @param runName 流水线运行名称
     * @param nodeName 日志所属节点名称
     * @param tenantId  生效租户 —— **平台管理员（代管轨）必须显式给**，否则 k8s-server 会以
     *                  「管理员代操作需显式指定 tenantId」拒掉（租户用户不用给，token 说了算）
     * @param sinceTime 增量游标（上一批返回的 {@code cursor}）；为空 = 从头全量
     */
    @Schema(description = "流水线运行日志查询条件，可限定到单个节点")
    public record RunLogsRequest(
            @Schema(description = "流水线运行名称") String runName,
            @Schema(description = "日志所属节点名称") String nodeName,
            @Schema(description = "生效租户") String tenantId,
            @Schema(description = "增量游标（上一批返回的 cursor）；为空 = 从头全量") String sinceTime) {
    }

    /**
     * 库里的那行 → 调 k8s-server 用的上下文。
     *
     * <p>**cluster/namespace 取库里存的**（run 名是调用方给的，不带边界）；租户取
     * {@link AuthContext#effectiveTenantId}：自管轨以 token 为准，代管轨（平台管理员）用请求里
     * 显式指定的那个 —— 否则 k8s-server 会以「管理员代操作需显式指定 tenantId」拒掉
     * （2026-10-15 用户在真环境撞到过这条）。
     */
    private PipelineRunContext contextOf(PlatformPipelineRun run, String requestedTenantId) {
        return new PipelineRunContext(run.getClusterId(), run.getNamespace(),
                auth.effectiveTenantId(requestedTenantId));
    }

    private String currentUser() {
        TokenUserInfo u = auth.current();
        return u == null ? null : u.getUsername();
    }
}

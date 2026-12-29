package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.platformapi.models.PipelineFileChangeDTO;
import com.coding.platformapi.models.PipelineFilePatchDTO;
import com.coding.platformapi.models.PipelineSourceRefDTO;
import com.coding.platformapi.outbound.BoundedQueryExecutor;
import com.coding.platformapi.outbound.BoundedQueryExecutor.Deadline;
import com.coding.platformapi.outbound.OutboundProxy;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jgit.api.FetchCommand;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.LsRemoteCommand;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.diff.Edit;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectLoader;
import org.eclipse.jgit.lib.ObjectReader;
import org.eclipse.jgit.patch.FileHeader;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevTag;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.HttpTransport;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.eclipse.jgit.transport.http.HttpConnection;
import org.eclipse.jgit.transport.http.HttpConnectionFactory2;
import org.eclipse.jgit.transport.http.JDKHttpConnectionFactory;
import org.eclipse.jgit.treewalk.CanonicalTreeParser;
import org.eclipse.jgit.treewalk.filter.PathFilter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 触发前解析 git 节点实际会拉到的 commit（并把结果留成运行行上的 {@code source_json}），
 * 外加按需算出两个提交之间的**文件级变更清单**。
 *
 * <h2>为什么在 platform-api</h2>
 * 凭据明文与出站代理本来就在这一层（「测试连接」{@code CredentialProbeClient} 就是从 api
 * 进程访问 git host 的），而「基线是哪次运行」是业务判断。k8s-server 保持零业务 ——
 * 它只在渲染时接收 {@code pins}（节点 id → sha），不解释含义。
 *
 * <h2>三个不要</h2>
 * <ul>
 *   <li><b>不自己去查凭据表</b>：一律走 {@link CredentialService#resolveForPipeline} ——
 *       它同时校验类型、租户可见、是否勾了「允许在流水线里使用」。预览不能成为凭据读取旁路。</li>
 *   <li><b>不落盘凭据</b>：用 JGit 的 {@code UsernamePasswordCredentialsProvider}（只在内存），
 *       临时仓库里不写 {@code .netrc}；用完递归删。</li>
 *   <li><b>不假装知道</b>：仓库不可达 / 分支不存在 / 服务端不允许按 sha 浅取 —— 都如实回
 *       {@code error}/{@code warning}，让运行照旧可走，而不是猜一个提交。</li>
 * </ul>
 *
 * <h2>两档开销，别混用</h2>
 * <ul>
 *   <li><b>只用 ls-remote</b>（打开触发框、触发时落库）：一行一个 ref，不下载对象，通常 &lt;1s；</li>
 *   <li><b>浅取 + diff</b>（用户点「查看变更」）：会把目标提交的整棵快照下下来 ——
 *       普通仓库几秒，monorepo 可能几十秒几百 MB。**只能由用户主动触发**，不能放在
 *       打开对话框或触发的关键路径上。</li>
 * </ul>
 */
@Slf4j
@Service
public class SourcePreviewService {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** 完整 commit sha：钉住值只接受这一种形状（短 sha 在预览里给，不能当 pin 用）。 */
    private static final Pattern FULL_SHA = Pattern.compile("^[0-9a-f]{40}$");

    /** 在最近的成功运行中寻找同节点、仓库和分支或标签的基线。 */
    private static final int RECENT_RUNS = 20;

    private final CredentialService credentials;
    private final PlatformPipelineRunMapper runMapper;
    /** 单位：秒（JGit 的 timeout 就是秒）。**每个 JGit 命令**一份，不是整次请求一份。 */
    private final int timeoutSeconds;
    /** 读提交头部（找 parent 行）时最多看这么多字节 —— 头部就那么几行。 */
    private static final int PARENT_PROBE_BYTES = 64 * 1024;

    /** 单个文件的补丁最多回多少行 / 多少字节（超了标 truncated，界面说清楚）。 */
    private static final int MAX_PATCH_LINES = 400;
    private static final int MAX_PATCH_BYTES = 512 * 1024;

    /** 一次最多回多少条文件变更（多的只算总数，界面标「另有 N 个未显示」）。 */
    private final int maxFiles;

    private static final int DEFAULT_CONCURRENCY = 16;
    private static final int DEFAULT_PER_REQUEST = 4;
    private static final long DEFAULT_BATCH_TIMEOUT_MS = 30_000L;

    private final BoundedQueryExecutor queries;
    private final long batchTimeoutMs;

    /** 使用默认的批次限制，单条 Git 命令超时仍由调用方提供。 */
    public SourcePreviewService(CredentialService credentials, PlatformPipelineRunMapper runMapper,
                                OutboundProxy proxy, int timeoutMs, int maxFiles) {
        this(credentials, runMapper, proxy, timeoutMs, maxFiles,
                DEFAULT_CONCURRENCY, DEFAULT_PER_REQUEST, DEFAULT_BATCH_TIMEOUT_MS);
    }

    /**
     * 配置源码预览的 Git 访问限制，同时设置 JGit 进程内共享的 HTTP 连接工厂。
     * 连接工厂按平台出站策略为每个目标选择代理。
     *
     * @param credentials 按流水线连接和租户身份解析 Git 凭据
     * @param runMapper 查找最近成功的运行作为差异比较基线
     * @param proxy 为 Git HTTP 请求选择代理或直连
     * @param timeoutMs Git 访问超时，输入毫秒，转换为整秒后至少为 5 秒
     * @param maxFiles 差异清单最多展示的文件数，最小为 1
     * @param concurrency 当前 API 实例可同时解析的 Git 节点总数
     * @param perRequest 单次源码预览同时解析的节点数
     * @param batchTimeoutMs 排队和所有节点共同使用的等待上限，单位毫秒
     */
    @Autowired
    public SourcePreviewService(CredentialService credentials,
                                PlatformPipelineRunMapper runMapper,
                                OutboundProxy proxy,
                                @Value("${platform.pipeline.preview.timeout-ms:30000}") int timeoutMs,
                                @Value("${platform.pipeline.preview.max-files:200}") int maxFiles,
                                @Value("${platform.pipeline.preview.max-concurrent:16}") int concurrency,
                                @Value("${platform.pipeline.preview.max-per-request:4}") int perRequest,
                                @Value("${platform.pipeline.preview.batch-timeout-ms:30000}") long batchTimeoutMs) {
        if (batchTimeoutMs < 1) {
            throw new IllegalArgumentException("源码预览整批超时必须为正数");
        }
        this.batchTimeoutMs = batchTimeoutMs;
        this.queries = new BoundedQueryExecutor(concurrency, perRequest,
                Thread.ofVirtual().name("source-preview-", 0).inheritInheritableThreadLocals(false).factory());
        this.credentials = credentials;
        this.runMapper = runMapper;
        this.timeoutSeconds = Math.max(5, timeoutMs / 1000);
        this.maxFiles = Math.max(1, maxFiles);
        // ⚠️ JGit 的代理只能从**连接工厂**拿（Transport 上没有 setProxy）。这里装一个
        //    「按 OutboundProxy 白名单选代理」的工厂 —— 与「测试连接」同一条出站规则：
        //    白名单里的外网 git host 走代理，内网直连。全局只有 platform-api 用 JGit。
        HttpTransport.setConnectionFactory(new ProxyAwareConnectionFactory(proxy.selector()));
    }

    // ------------------------------------------------------------------ 对外

    /**
     * 远程仓库可用的分支与标签。
     *
     * @param branches 远端分支
     * @param tags 远端标签
     */
    @Schema(description = "远程源码仓库可用的分支与标签")
    public record RemoteRefs(
            @Schema(description = "远端分支") List<String> branches,
            @Schema(description = "远端标签") List<String> tags) {
    }

    /** 只接受已鉴权流水线的画布。仓库和凭据都由节点决定，调用端只选择节点。 */
    public RemoteRefs refs(String canvasJson, String nodeId, String tenantId) {
        GitNode node = gitNodes(canvasJson).stream()
                .filter(n -> StringUtils.hasText(nodeId) && nodeId.equals(n.nodeId()))
                .findFirst()
                .orElseThrow(() -> new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                        "流水线中找不到指定的 Git 节点"));
        if (!StringUtils.hasText(node.repo())) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "这个节点没有填仓库地址");
        }
        // 按所选 Git 节点的连接和当前租户解析远程查询凭据。
        CredentialsProvider cred = credentialsFor(node.connectionId(), tenantId);
        Map<String, Ref> refs;
        try {
            // 先规范化节点仓库地址，再一次列出远程引用供分支和标签筛选。
            refs = listRemote(normalizeRepo(node.repo()), cred);
        } catch (Exception e) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "读取分支和标签失败，请检查仓库连接或重试");
        }
        // git clone --branch 与预览均优先解析同名分支，不能把选不到的同名标签列给用户。
        List<String> branches = refs.keySet().stream()
                .filter(name -> name.startsWith(Constants.R_HEADS))
                .map(name -> name.substring(Constants.R_HEADS.length())).sorted().toList();
        List<String> tags = refs.keySet().stream()
                .filter(name -> name.startsWith(Constants.R_TAGS) && !name.endsWith("^{}"))
                .map(name -> name.substring(Constants.R_TAGS.length()))
                .filter(name -> !refs.containsKey(Constants.R_HEADS + name)).sorted().toList();
        return new RemoteRefs(branches, tags);
    }

    /**
     * 触发前预览：逐个 git 节点解析「分支/标签 → 实际 commit」，**不下载对象**。
     *
     * <p>打开触发框走这一档：只 ls-remote（一行一个 ref）。提交标题与文件清单要浅取整棵树，
     * 不该在打开对话框时付这个代价 —— 用户点「查看变更」才走 {@link #preview(String, String, String, boolean)}。
     *
     * @param pipelineId 找基线用（最近一次成功运行的 source_json）；可为 null（新流水线）
     * @param canvasJson **裁剪后**的画布（只含本次真要跑的节点）
     */
    public List<PipelineSourceRefDTO> preview(String pipelineId, String canvasJson, String callerTenantId) {
        return resolve(pipelineId, canvasJson, callerTenantId, Map.of(), false);
    }

    /**
     * 同上，但 {@code withDiff = true} 时浅取提交对象并算文件级变更（用户主动点「查看变更」）。
     *
     * <p>⚠️ 这一档会把目标提交（以及基线提交）的整棵快照下载到临时目录 —— 慢、且吃带宽。
     * 失败只降级成「没有变更清单」，sha 与运行不受影响。
     */
    public List<PipelineSourceRefDTO> preview(String pipelineId, String canvasJson,
                                              String callerTenantId, boolean withDiff) {
        return resolve(pipelineId, canvasJson, callerTenantId, Map.of(), withDiff);
    }

    /**
     * 解析每个 git 节点的源码信息。
     *
     * @param pins        本次运行**钉住**的提交（节点 id → 完整 sha）。非空时该节点不再 ls-remote，
     *                    直接按这个 sha 记录 —— 用户看到的就是这次真正构建的那个。
     * @param withDiff    是否浅取提交对象（标题/作者/父提交）并算变更清单。**只有用户点「查看变更」才要**：
     *                    触发是运行的关键路径，为一个展示用的标题去下载整棵树不值得。
     */
    public List<PipelineSourceRefDTO> resolve(String pipelineId, String canvasJson,
                                              String callerTenantId, Map<String, String> pins,
                                              boolean withDiff) {
        List<GitNode> nodes = gitNodes(canvasJson);
        if (nodes.isEmpty()) {
            return List.of();
        }
        // 同一画布只查一次历史，首个拿到提交的节点负责查询。没有成功解析的节点时不访问历史表。
        PreviewBatch batch = new PreviewBatch(callerTenantId, withDiff, queries.deadline(batchTimeoutMs),
                new FutureTask<>(() -> loadRecentRuns(pipelineId)));
        List<NodeQuery> queriesInOrder = new ArrayList<>(nodes.size());
        for (GitNode node : nodes) {
            String pin = pins == null ? null : pins.get(node.nodeId());
            queriesInOrder.add(new NodeQuery(node, batch, pin));
        }
        // 等待容量的时间也计入整批超时。完成后按画布顺序读取结果，单个失败不影响其他节点。
        queries.execute(queriesInOrder.stream().map(query -> query.task).toList(), batch.deadline());
        List<PipelineSourceRefDTO> results = new ArrayList<>(nodes.size());
        for (NodeQuery query : queriesInOrder) {
            PipelineSourceRefDTO row = query.result();
            results.add(row);
            if (row.error() != null) {
                // 只记录节点在画布中的顺序，错误原文可能包含仓库地址或连接信息。
                log.warn("解析 git 节点源码失败，当前为第 {} 个 Git 节点", results.size());
            }
        }
        return results;
    }

    /** 停机时通知仍在执行的只读查询结束，临时仓库仍由创建它的线程清理。 */
    @PreDestroy
    void shutdown() {
        queries.close();
    }

    /**
     * 同一次解析共享的只读输入和历史查询，不能跨流水线或租户复用。
     *
     * @param tenantId 本次调用的租户身份
     * @param withDiff 是否额外下载提交并计算文件变更
     * @param deadline 所有节点共用的截止时间
     * @param recent 只在需要对比基线时执行的最近成功记录查询
     */
    private record PreviewBatch(String tenantId, boolean withDiff, Deadline deadline,
                                FutureTask<List<PlatformPipelineRun>> recent) {
    }

    /** 每个节点持有独立结果。已确认的提交不会因为后续读取历史或下载变更超时而丢失。 */
    private final class NodeQuery {
        private final GitNode node;
        private final FutureTask<PipelineSourceRefDTO> task;
        private volatile Resolved commit;
        private volatile Baseline base = new Baseline(null, "none", null);

        private NodeQuery(GitNode node, PreviewBatch batch, String pin) {
            this.node = node;
            this.task = new FutureTask<>(() -> resolveOne(this, batch, pin));
        }

        /** 超时后只读已完成的结果或已确认的提交，不再等待后台线程清理临时仓库。 */
        private PipelineSourceRefDTO result() {
            if (task.state() == Future.State.SUCCESS) {
                return task.resultNow();
            }
            if (task.state() == Future.State.FAILED && !(task.exceptionNow() instanceof CancellationException)) {
                log.warn("解析 git 节点源码失败，异常类型 {}", task.exceptionNow().getClass().getSimpleName());
                return PipelineSourceRefDTO.failed(node.nodeId(), node.repo(), node.revision(), "解析出错");
            }
            String reason = Thread.currentThread().isInterrupted() ? "解析被中断" : "源码解析超时或已取消";
            Resolved known = commit;
            if (known == null) {
                return PipelineSourceRefDTO.failed(node.nodeId(), node.repo(), node.revision(), reason);
            }
            // 已通过连接校验且解析出了 SHA，只有附加信息缺失，仍允许调用方使用该提交。
            Baseline baseline = base;
            return PipelineSourceRefDTO.resolved(node.nodeId(), node.repo(), node.revision(), known.kind(),
                    known.sha(), shortSha(known.sha()), baseline.sha(), baseline.kind(), baseline.runName(), reason);
        }
    }

    /** 触发时落库用：任何失败都不抛出（预览不是运行的前提）。走轻的那一档，不下载对象。 */
    public String sourceJsonOrNull(String pipelineId, String canvasJson,
                                   String callerTenantId, Map<String, String> pins) {
        try {
            List<PipelineSourceRefDTO> sources = resolve(pipelineId, canvasJson, callerTenantId,
                    pins, false);
            return sources.isEmpty() ? null : JSON.writeValueAsString(sources);
        } catch (RuntimeException e) {
            log.warn("解析流水线源码信息失败，本次运行不记录提交，异常类型 {}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 一次历史运行的变更清单：按落库的 {@code sha/baseSha} 现算。
     *
     * <p>为什么不落库清单：一次格式化能改几千个文件，体积不可控；而 sha 是廉价的、
     * 且永远够用来重算。代价是凭据/仓库当时可用 —— 都不可用时如实回原因。
     *
     * @param target 从运行行的 {@code source_json} + {@code canvas_json} 拼出来（见
     *               {@code PipelineRunService#diff}）
     */
    public PipelineSourceRefDTO diff(DiffTarget target, String callerTenantId) {
        CredentialsProvider cred;
        try {
            // 历史运行只保留连接标识，查询差异时仍按当前身份解析可用凭据。
            cred = credentialsFor(target.connectionId(), callerTenantId);
        } catch (RuntimeException e) {
            // 凭据不可用时保留运行已记录的提交及基线，附上本次无法比较的原因。
            return PipelineSourceRefDTO.resolved(target.nodeId(), target.repo(), target.revision(),
                    target.kind(), target.sha(), shortSha(target.sha()),
                    target.baseSha(), target.baseKind(), target.baseRunName(),
                    "连接不可用：" + messageOf(e));
        }

        RepoSession session;
        try {
            // 按历史仓库地址创建本次查询专用的临时会话，读取提交和比较差异共用它。
            session = new RepoSession(normalizeRepo(target.repo()), cred, timeoutSeconds);
        } catch (RuntimeException e) {
            // 临时仓库创建失败时仍返回已知提交和基线，只有变更明细不可用。
            return PipelineSourceRefDTO.resolved(target.nodeId(), target.repo(), target.revision(),
                    target.kind(), target.sha(), shortSha(target.sha()),
                    target.baseSha(), target.baseKind(), target.baseRunName(),
                    "创建临时仓库失败：" + messageOf(e));
        }
        // 预览结束后关闭仓库会话，异常退出也走同一清理路径。
        try {
            CommitInfo info = session.readCommit(target.sha());
            DiffResult diff = null;
            String warning = info == null ? "取不到提交信息（可能是不允许按 sha 浅取的仓库）" : null;
            if (info != null && StringUtils.hasText(target.baseSha())
                    && !target.baseSha().equals(target.sha())) {
                try {
                    diff = session.diff(target.baseSha(), target.sha(), maxFiles);
                } catch (Exception e) {
                    warning = "变更清单不可用：" + messageOf(e);
                }
            }
            return new PipelineSourceRefDTO(target.nodeId(), target.repo(), target.revision(),
                    target.kind(), target.sha(), shortSha(target.sha()),
                    info == null ? null : info.subject(),
                    info == null ? null : info.author(),
                    info == null ? null : info.committedAt(),
                    target.baseSha(), target.baseKind(), target.baseRunName(),
                    diff == null ? null : diff.files(), diff == null ? 0 : diff.fileCount(),
                    diff == null ? 0 : diff.additions(), diff == null ? 0 : diff.deletions(),
                    diff != null && diff.truncated(),
                    warning, null);
        } finally {
            session.close();
        }
    }

    /** 钉住值形状校验；不合法直接拒（不会静默丢掉一个用户以为生效的 pin）。 */
    public static boolean isFullSha(String s) {
        return s != null && FULL_SHA.matcher(s.trim()).matches();
    }

    /**
     * 单个文件的补丁正文 —— 变更清单里点开某一行时才走这里。
     *
     * <p>注意代价：JGit 要先把两棵树取进来才比得出来，所以**和 {@link #diff} 一样重**
     * （差别只在返回体）。这也是它不跟着清单一起返回的原因。
     */
    public PipelineFilePatchDTO patch(String repo, String connectionId, String sha, String baseSha,
                                      String path, String callerTenantId) {
        if (!StringUtils.hasText(repo) || !StringUtils.hasText(path)) {
            return PipelineFilePatchDTO.failed(path, "缺少仓库地址或文件路径");
        }
        if (!isFullSha(sha) || !isFullSha(baseSha)) {
            return PipelineFilePatchDTO.failed(path, "提交 sha 不完整，取不到补丁");
        }
        if (sha.equals(baseSha)) {
            return PipelineFilePatchDTO.failed(path, "与基线是同一个提交，没有变更");
        }
        CredentialsProvider cred;
        try {
            // 用当前调用者的租户身份校验仓库连接，再读取文件补丁。
            cred = credentialsFor(connectionId, callerTenantId);
        } catch (RuntimeException e) {
            // 连接不可用时只返回当前文件的预览失败结果。
            return PipelineFilePatchDTO.failed(path, "连接不可用：" + messageOf(e));
        }
        RepoSession session;
        try {
            session = new RepoSession(normalizeRepo(repo), cred, timeoutSeconds);
        } catch (RuntimeException e) {
            // 临时仓库未能建立时直接返回失败，避免继续读取提交。
            return PipelineFilePatchDTO.failed(path, "创建临时仓库失败：" + messageOf(e));
        }
        // 预览结束后关闭仓库会话，异常退出也走同一清理路径。
        try {
            if (session.readCommit(sha) == null) {
                return PipelineFilePatchDTO.failed(path,
                        "取不到提交信息（可能是不允许按 sha 浅取的仓库）");
            }
            // 仅比较所选文件，超过行数上限时在补丁结果中标记截断。
            PatchText p = session.patchOf(baseSha, sha, path, MAX_PATCH_LINES);
            String error = p.text() == null && !p.binary()
                    ? "这个文件在两个提交之间没有变化" : null;
            return new PipelineFilePatchDTO(path, p.text(), p.truncated(), p.binary(), error);
        } catch (Exception e) {
            // 读取异常与文件没有变更分别处理，异常保留为该文件的失败原因。
            return PipelineFilePatchDTO.failed(path, "取不到补丁：" + messageOf(e));
        } finally {
            session.close();
        }
    }

    /**
     * 历史运行按需算 diff 需要的全部输入（都来自运行行，不来自今天的流水线定义）。
     *
     * @param nodeId 节点标识
     * @param repo 源码仓库
     * @param revision 请求的源码版本
     * @param connectionId 仓库连接标识
     * @param kind 版本引用类型
     * @param sha 目标提交哈希
     * @param baseSha 基准提交哈希
     * @param baseKind 基准提交的来源类型
     * @param baseRunName 基准提交对应的运行名称
     */
    public record DiffTarget(String nodeId, String repo, String revision, String connectionId,
                             String kind, String sha, String baseSha, String baseKind,
                             String baseRunName) {
    }

    // ------------------------------------------------------------------ 单节点

    /** 先验证连接并确认目标提交，再按需查询基线和变更清单。单个节点失败不阻断其他节点。 */
    private PipelineSourceRefDTO resolveOne(NodeQuery query, PreviewBatch batch, String pin) {
        GitNode node = query.node;
        String repo = node.repo();
        if (!StringUtils.hasText(repo)) {
            return PipelineSourceRefDTO.failed(node.nodeId(), "", node.revision(), "这个节点没有填仓库地址");
        }
        CredentialsProvider cred;
        try {
            // 按本批预览的调用者身份核对当前 Git 节点使用的连接。
            cred = credentialsFor(node.connectionId(), batch.tenantId());
        } catch (RuntimeException e) {
            // 先检查预览是否已超时或取消，再决定能否返回单节点的连接错误。
            batch.deadline().check();
            return PipelineSourceRefDTO.failed(node.nodeId(), repo, node.revision(),
                    "连接不可用：" + messageOf(e));
        }

        // 凭据服务可能在取消后才返回，不能接着执行 Git 命令或读取基线。
        batch.deadline().check();
        String url = normalizeRepo(repo);
        Resolved resolved;
        try {
            // 指定提交后直接使用该 SHA，跳过分支和标签解析。前面的连接检查仍然执行。
            resolved = StringUtils.hasText(pin) ? new Resolved(pin.trim(), "pinned")
                    : resolveRef(url, node.revision(), cred);
        } catch (Exception e) {
            // 取消或超时优先于仓库解析错误，已过期的任务不再生成普通失败结果。
            batch.deadline().check();
            return PipelineSourceRefDTO.failed(node.nodeId(), repo, node.revision(),
                    "解析仓库失败：" + messageOf(e));
        }

        // 远程解析完成后再次检查期限，避免过期任务继续读取提交基线。
        batch.deadline().check();
        query.commit = resolved;
        String sha = resolved.sha();
        String kind = resolved.kind();
        // 轻量解析只查上次成功的提交，不下载对象。
        if (!batch.withDiff()) {
            // 未请求差异时只查已有运行基线，无需创建临时仓库。
            Baseline base = baseline(batch, node, null);
            // 返回完整提交、展示短码及可用基线，跳过提交内容和文件变更查询。
            return PipelineSourceRefDTO.resolved(node.nodeId(), repo, node.revision(), kind, sha,
                    shortSha(sha), base.sha(), base.kind(), base.runName(), null);
        }

        // 重的那一档：一个节点一个临时仓库，两棵树只下一次
        RepoSession session;
        try {
            session = new RepoSession(url, cred, timeoutSeconds);
        } catch (RuntimeException e) {
            // 创建临时仓库失败后仍尝试从已有运行记录取得比较基线。
            Baseline base = baseline(batch, node, null);
            // 保留已解析的提交标识和基线，将临时仓库故障作为差异不可用的原因。
            return PipelineSourceRefDTO.resolved(node.nodeId(), repo, node.revision(), kind, sha,
                    shortSha(sha), base.sha(), base.kind(), base.runName(),
                    "创建临时仓库失败：" + messageOf(e));
        }
        // 预览结束后关闭仓库会话，异常退出也走同一清理路径。
        try {
            batch.deadline().check();
            CommitInfo info = session.readCommit(sha);
            // 没有可复用的运行记录时，仍使用本次提交的第一个父提交。
            Baseline base = baseline(batch, node, info == null ? null : info.parentSha());
            query.base = base;
            batch.deadline().check();
            DiffResult diff = null;
            String warning = info == null
                    ? "取不到提交信息（可能是不允许按 sha 浅取的仓库）" : null;
            // 能读取目标提交且基线不同时才下载基线。失败时保留两端的 SHA 和已取得的提交信息。
            boolean compare = info != null && StringUtils.hasText(base.sha()) && !base.sha().equals(sha);
            try {
                diff = compare ? session.diff(base.sha(), sha, maxFiles) : null;
            } catch (Exception e) {
                batch.deadline().check();
                warning = "变更清单不可用：" + messageOf(e);
            }
            return new PipelineSourceRefDTO(node.nodeId(), repo, node.revision(), kind, sha,
                    shortSha(sha),
                    info == null ? null : info.subject(),
                    info == null ? null : info.author(),
                    info == null ? null : info.committedAt(),
                    base.sha(), base.kind(), base.runName(),
                    diff == null ? null : diff.files(), diff == null ? 0 : diff.fileCount(),
                    diff == null ? 0 : diff.additions(), diff == null ? 0 : diff.deletions(),
                    diff != null && diff.truncated(),
                    warning, null);
        } finally {
            session.close();
        }
    }

    private CredentialsProvider credentialsFor(String connectionId, String callerTenantId) {
        if (!StringUtils.hasText(connectionId)) {
            return null; // 匿名拉取（公开仓库）
        }
        PipelineConnectionRef ref =
                credentials.resolveForPipeline(connectionId, "GIT", callerTenantId);
        if (ref.anonymous()) {
            return null; // 只接受授权后的显式匿名连接
        }
        return new UsernamePasswordCredentialsProvider(ref.username(), ref.secret());
    }

    private Map<String, Ref> listRemote(String url, CredentialsProvider cred) throws Exception {
        LsRemoteCommand cmd = Git.lsRemoteRepository()
                .setRemote(url)
                // ⚠️ **不要** setHeads/setTags：那会把返回的 ref 过滤成只有 heads/tags，
                //    默认分支靠的 `HEAD` 就不在里面了（setRefSpecs 只匹配 refs/heads/* 与 refs/tags/*）。
                //    全量返回没问题 —— ls-remote 只有一行一个 ref，不下载对象。
                .setTimeout(timeoutSeconds);
        if (cred != null) {
            cmd.setCredentialsProvider(cred);
        }
        return cmd.callAsMap();
    }

    /** 分支/标签 → 实际 commit。默认分支取 {@code HEAD}；优先 heads，其次 tags（与 git clone --branch 同序）。 */
    private Resolved resolveRef(String url, String revision, CredentialsProvider cred) throws Exception {
        Map<String, Ref> refs = listRemote(url, cred);
        if (!StringUtils.hasText(revision)) {
            Ref head = refs.get("HEAD");
            if (head == null) {
                throw new IllegalStateException("仓库没有报告默认分支（HEAD）");
            }
            return new Resolved(commitIdOf(head), "default");
        }
        String rev = revision.trim();
        Ref branch = refs.get("refs/heads/" + rev);
        if (branch != null) {
            return new Resolved(commitIdOf(branch), "branch");
        }
        Ref tag = refs.get("refs/tags/" + rev);
        if (tag != null) {
            // 附注标签：ref 指向 tag 对象，取 peeled 才是 commit
            return new Resolved(commitIdOf(tag), "tag");
        }
        throw new IllegalStateException("分支/标签不存在：" + rev);
    }

    private static String commitIdOf(Ref ref) {
        ObjectId id = ref.getPeeledObjectId() != null ? ref.getPeeledObjectId() : ref.getObjectId();
        return id == null ? null : id.name();
    }

    // ------------------------------------------------------------------ 基线

    /** 单次画布解析共享最近的成功运行，读取失败时所有节点都按没有历史处理。 */
    private List<PlatformPipelineRun> loadRecentRuns(String pipelineId) {
        if (!StringUtils.hasText(pipelineId)) {
            return List.of();
        }
        try {
            return runMapper.listRecentSucceeded(pipelineId, RECENT_RUNS);
        } catch (RuntimeException e) {
            log.warn("取最近成功运行失败，跳过历史基线，异常类型 {}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 共享查询结果后仍逐节点匹配仓库和版本。未命中时退回父提交。 */
    private Baseline baseline(PreviewBatch batch, GitNode node, String parentSha) {
        batch.deadline().check();
        // FutureTask 只执行一次。首个节点查询，其余节点等待同一份结果。
        batch.recent().run();
        List<PlatformPipelineRun> recent;
        try {
            recent = batch.recent().get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("历史基线查询被中断");
        } catch (ExecutionException failed) {
            throw new IllegalStateException("历史基线查询失败", failed.getCause());
        }
        batch.deadline().check();
        for (PlatformPipelineRun run : recent) {
            String sha = shaOfNode(run.getSourceJson(), node);
            if (isFullSha(sha)) {
                return new Baseline(sha, "last-success", run.getRunName());
            }
        }
        if (StringUtils.hasText(parentSha)) {
            return new Baseline(parentSha, "parent", null);
        }
        return new Baseline(null, "none", null);
    }

    /** 钉住的提交 kind 为 pinned，仍保留实际请求的 revision。缺少仓库信息的历史记录不作为基线。 */
    private static String shaOfNode(String sourceJson, GitNode node) {
        if (!StringUtils.hasText(sourceJson)) {
            return null;
        }
        try {
            JsonNode arr = JSON.readTree(sourceJson);
            if (!arr.isArray()) {
                return null;
            }
            for (JsonNode n : arr) {
                if (node.nodeId().equals(n.path("nodeId").asString(null))
                        && normalizeRepo(node.repo()).equals(normalizeRepo(n.path("repo").asString("")))
                        && node.revision().trim().equals(n.path("revision").asString("").trim())) {
                    return n.path("sha").asString(null);
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        return null;
    }

    // ------------------------------------------------------------------ 临时仓库

    /**
     * 一个节点一个临时仓库：浅取提交对象、读元数据、算 diff 都在这里，
     * 两棵树只下一遍（{@code readCommit} 先下的那棵 head 树，diff 直接复用）。
     *
     * <p>{@code close()} 递归删目录；凭据只在内存（不写 {@code .netrc}）。
     */
    private static final class RepoSession implements AutoCloseable {

        private final Git git;
        private final Path dir;
        private final String url;
        private final CredentialsProvider cred;
        private final int timeoutSeconds;

        private RepoSession(String url, CredentialsProvider cred, int timeoutSeconds) {
            this.url = url;
            this.cred = cred;
            this.timeoutSeconds = timeoutSeconds;
            Path created = null;
            Git opened = null;
            try {
                created = Files.createTempDirectory("pipe-preview-");
                opened = Git.init().setDirectory(created.toFile()).call();
            } catch (Exception e) {
                deleteQuietly(created);
                throw new IllegalStateException(e.getMessage(), e);
            }
            this.dir = created;
            this.git = opened;
        }

        /** 按 sha 浅取到一个临时 ref —— git 协议允许 depth 1 只取那一个提交（整棵树）。 */
        private void fetch(String sha, String refName) throws Exception {
            FetchCommand fetch = git.fetch()
                    .setRemote(url)
                    .setRefSpecs(new RefSpec("+" + sha + ":" + refName))
                    .setDepth(1)
                    .setTimeout(timeoutSeconds);
            if (cred != null) {
                fetch.setCredentialsProvider(cred);
            }
            fetch.call();
        }

        /**
         * 浅取一个 commit 并读元数据（标题/作者/时间/父提交）。
         *
         * <p>失败返回 null（调用方只给 warning，不影响 sha）：最常见的失败是自建源禁止按 sha
         * 浅取（{@code uploadpack.allowReachableSHA1InWant=false}）—— 那种源上「钉住」仍会在
         * 运行时由 git 节点自己核对/报错，预览这边不该因此挡住运行。
         */
        private CommitInfo readCommit(String sha) {
            try {
                fetch(sha, "refs/preview/head");
                try (RevWalk walk = new RevWalk(git.getRepository())) {
                    RevObject any = walk.parseAny(ObjectId.fromString(sha));
                    if (any instanceof RevTag tag) {
                        any = walk.peel(tag);
                    }
                    RevCommit commit = walk.parseCommit(any);
                    return new CommitInfo(commit.getShortMessage(), commit.getAuthorIdent().getName(),
                            Instant.ofEpochSecond(commit.getCommitTime()).toString(),
                            firstParentOf(git.getRepository(), commit));
                }
            } catch (Exception e) {
                log.info("浅取提交信息失败（不影响运行），异常类型 {}", e.getClass().getSimpleName());
                return null;
            }
        }

        /**
         * 两个提交之间的文件级变更（{@code git diff --name-status} + 增删行数）。
         *
         * <p>depth 1 够用：{@code diff A B} 只需要两棵树，不需要共同祖先 ——
         * 所以「相差几个提交」这类需要完整历史的统计这里**不提供**。
         *
         * <p>前置：head 已经由 {@link #readCommit} 取进来（同一个临时仓库）。
         */
        private DiffResult diff(String baseSha, String headSha, int maxFiles) throws Exception {
            fetch(baseSha, "refs/preview/base");
            Repository repo = git.getRepository();
            try (ObjectReader reader = repo.newObjectReader();
                 RevWalk walk = new RevWalk(repo);
                 DiffFormatter df = new DiffFormatter(OutputStream.nullOutputStream())) {
                RevCommit base = walk.parseCommit(ObjectId.fromString(baseSha));
                RevCommit head = walk.parseCommit(ObjectId.fromString(headSha));
                CanonicalTreeParser a = new CanonicalTreeParser();
                a.reset(reader, base.getTree());
                CanonicalTreeParser b = new CanonicalTreeParser();
                b.reset(reader, head.getTree());

                df.setRepository(repo);
                // 改名要认成 R 而不是「一堆 A + 一堆 D」—— 否则界面会把一次 mv 读成两份代码
                df.setDetectRenames(true);

                List<DiffEntry> entries = df.scan(a, b);
                List<PipelineFileChangeDTO> files = new ArrayList<>();
                int adds = 0;
                int dels = 0;
                for (DiffEntry entry : entries) {
                    String status = statusOf(entry);
                    // 删除的文件没有新路径（JGit 给的是 /dev/null），改名要带上原路径
                    String path = "D".equals(status) ? entry.getOldPath() : entry.getNewPath();
                    String oldPath = ("R".equals(status) || "C".equals(status))
                            ? entry.getOldPath() : null;

                    FileHeader fh = df.toFileHeader(entry);
                    boolean binary = fh.getPatchType() == FileHeader.PatchType.BINARY;
                    int add = 0;
                    int del = 0;
                    if (!binary) {
                        for (Edit edit : fh.toEditList()) {
                            switch (edit.getType()) {
                                case INSERT -> add += edit.getLengthB();
                                case DELETE -> del += edit.getLengthA();
                                case REPLACE -> {
                                    add += edit.getLengthB();
                                    del += edit.getLengthA();
                                }
                                default -> { /* EMPTY：没有可数的行 */ }
                            }
                        }
                    }
                    adds += add;
                    dels += del;
                    // 行数统计照常累加（要的是总数），只是列表不再追加
                    if (files.size() < maxFiles) {
                        files.add(new PipelineFileChangeDTO(path, status, oldPath, add, del, binary));
                    }
                }
                return new DiffResult(files, entries.size(), adds, dels, entries.size() > maxFiles);
            }
        }

        /**
         * 这个提交的第一个父提交（合并提交取第一条）。
         *
         * <p>⚠️ 不能读 {@code RevCommit.getParentCount()}：depth 1 取下来的提交是 **shallow 边界提交**，
         * JGit（与 git CLI 的 {@code rev-parse HEAD^} 一样）把它当成「没有父提交」。而
         * 「首次运行的基线 = 上一提交」正需要这个 id —— 所以直接读提交对象的原始字节里那行
         * {@code parent <sha>}。只多读几十字节，比再下载一整棵父树便宜得多。
         */
        private static String firstParentOf(Repository repo, ObjectId commitId) {
            try (ObjectReader reader = repo.newObjectReader()) {
                ObjectLoader loader = reader.open(commitId, Constants.OBJ_COMMIT);
                String raw = new String(loader.getCachedBytes(PARENT_PROBE_BYTES), StandardCharsets.UTF_8);
                // 头部到第一个空行为止，后面是提交说明 —— 只在头部里找 parent
                return raw.lines()
                        .takeWhile(line -> !line.isBlank())
                        .filter(line -> line.startsWith("parent "))
                        .findFirst()
                        .map(line -> line.substring("parent ".length()).trim())
                        .orElse(null);
            } catch (Exception e) {
                log.info("读父提交失败，基线退回上次成功运行，异常类型 {}", e.getClass().getSimpleName());
                return null;
            }
        }

        /**
         * 单个文件的补丁正文（点开某个文件时按需取）。
         *
         * <p>和 {@link #diff} 用同一套两棵树，只是加了 {@link PathFilter} 并把补丁**写出来**
         * 而不是只数行。行数/字节数上限由常量控制，超出明确标 {@code truncated}
         * —— 截断要让人看得见，不能悄悄少几行。
         */
        private PatchText patchOf(String baseSha, String headSha, String path, int maxLines)
                throws Exception {
            fetch(baseSha, "refs/preview/base");
            Repository repo = git.getRepository();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try (ObjectReader reader = repo.newObjectReader();
                 RevWalk walk = new RevWalk(repo);
                 DiffFormatter df = new DiffFormatter(buf)) {
                RevCommit base = walk.parseCommit(ObjectId.fromString(baseSha));
                RevCommit head = walk.parseCommit(ObjectId.fromString(headSha));
                CanonicalTreeParser a = new CanonicalTreeParser();
                a.reset(reader, base.getTree());
                CanonicalTreeParser b = new CanonicalTreeParser();
                b.reset(reader, head.getTree());

                df.setRepository(repo);
                df.setDetectRenames(true);
                df.setPathFilter(PathFilter.create(path));

                List<DiffEntry> entries = df.scan(a, b);
                if (entries.isEmpty()) {
                    return new PatchText(null, false, false);
                }
                // 二进制没有可读的补丁：别把「Binary files differ」当成内容给人看
                if (df.toFileHeader(entries.get(0)).getPatchType() == FileHeader.PatchType.BINARY) {
                    return new PatchText(null, false, true);
                }
                df.format(entries);
            }

            String raw = buf.toString(StandardCharsets.UTF_8);
            boolean truncated = buf.size() > MAX_PATCH_BYTES;
            if (truncated) {
                // 先按字节砍到上限附近，再按行切一次 —— 免得把多字节字符砍成半个
                raw = raw.substring(0, Math.min(raw.length(), MAX_PATCH_BYTES));
                raw = raw.substring(0, raw.lastIndexOf('\n') + 1);
            }
            List<String> lines = raw.lines().toList();
            if (lines.size() > maxLines) {
                return new PatchText(String.join("\n", lines.subList(0, maxLines)), true, false);
            }
            return new PatchText(raw, truncated, false);
        }

        private static String statusOf(DiffEntry entry) {
            return switch (entry.getChangeType()) {
                case ADD -> "A";
                case MODIFY -> "M";
                case DELETE -> "D";
                case RENAME -> "R";
                case COPY -> "C";
            };
        }

        /** 结束仓库会话并清理关联资源。 */
        @Override
        public void close() {
            try {
                git.close();
            } catch (RuntimeException failure) {
                // JGit 异常可能带远端地址。关闭失败仍需尝试清理本次临时仓库。
                log.warn("关闭源码预览仓库失败，异常类型 {}", failure.getClass().getSimpleName());
            }
            deleteQuietly(dir);
        }
    }

    // ------------------------------------------------------------------ 画布读取

    /**
     * 画布上的一个 git 节点（只取解析需要的四个字段）。
     *
     * @param nodeId 节点标识
     * @param repo 源码仓库
     * @param revision 源码版本引用
     * @param connectionId 仓库连接标识
     */
    record GitNode(String nodeId, String repo, String revision, String connectionId) {
    }

    /** 画布 JSON 里的 git 节点。⚠️ 字段名与 k8s-core 的 GitCloneNode 表单是跨模块契约。 */
    List<GitNode> gitNodes(String canvasJson) {
        if (!StringUtils.hasText(canvasJson)) {
            return List.of();
        }
        JsonNode nodes;
        try {
            nodes = JSON.readTree(canvasJson).path("nodes");
        } catch (RuntimeException e) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_CANVAS_INVALID,
                    "画布内容无法解析");
        }
        if (!nodes.isArray()) {
            return List.of();
        }
        List<GitNode> out = new ArrayList<>();
        for (JsonNode node : nodes) {
            if (!"git".equals(node.path("type").asString(null))) {
                continue;
            }
            JsonNode cfg = node.path("config");
            out.add(new GitNode(node.path("id").asString(null),
                    cfg.path("repo").asString(""),
                    cfg.path("revision").asString(""),
                    cfg.path("connectionId").asString("")));
        }
        return out;
    }

    // ------------------------------------------------------------------ 小工具

    /** 与 CredentialProbe 同一条约定：用户手输 host 是常态，缺 scheme 补 https。 */
    private static String normalizeRepo(String repo) {
        String r = repo.trim();
        return r.contains("://") ? r : "https://" + r;
    }

    private static String shortSha(String sha) {
        return sha == null || sha.length() < 7 ? sha : sha.substring(0, 7);
    }

    private static String messageOf(Throwable e) {
        String m = e.getMessage();
        return StringUtils.hasText(m) ? m : e.getClass().getSimpleName();
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        Map<String, Integer> failures = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException | SecurityException failure) {
                    // 继续清理其余文件，同一仓库按类型汇总，避免逐文件打印路径或大量重复日志。
                    failures.merge(failure.getClass().getSimpleName(), 1, Integer::sum);
                }
            });
        } catch (IOException | UncheckedIOException | SecurityException failure) {
            // 目录遍历会延迟读取文件，失败时保留原预览结果，不输出工作目录。
            log.warn("遍历源码预览临时目录失败，异常类型 {}", failure.getClass().getSimpleName());
        }
        if (!failures.isEmpty()) {
            log.warn("清理源码预览临时文件失败，各异常类型计数 {}", failures);
        }
    }

    /**
     * 解析后的提交标识及引用类型。
     *
     * @param sha 解析出的提交哈希
     * @param kind 版本引用类型
     */
    private record Resolved(String sha, String kind) {
    }

    /**
     * 提交主题、作者和提交信息。
     *
     * @param subject 提交标题
     * @param author 提交作者
     * @param committedAt 提交时间
     * @param parentSha 父提交哈希
     */
    private record CommitInfo(String subject, String author, String committedAt, String parentSha) {
    }

    /**
     * 差异比较所用的基准提交及来源运行。
     *
     * @param sha 比较基准的提交哈希
     * @param kind 基准来源，区分上次成功运行、父提交或无基准
     * @param runName 流水线运行名称
     */
    private record Baseline(String sha, String kind, String runName) {
    }

    /**
     * 文件变更列表和差异统计。
     *
     * @param files 文件变更列表
     * @param fileCount 变更文件总数
     * @param additions 新增行数
     * @param deletions 删除行数
     * @param truncated 结果是否被截断
     */
    private record DiffResult(List<PipelineFileChangeDTO> files, int fileCount,
                              int additions, int deletions, boolean truncated) {
    }

    /**
     * 一个文件的补丁：正文 + 截断/二进制标记。
     *
     * @param text 文件差异文本
     * @param truncated 是否已截断
     * @param binary 是否为二进制文件
     */
    private record PatchText(String text, boolean truncated, boolean binary) {
    }

    /**
     * JGit 的 HTTP 连接工厂：**按 OutboundProxy 的白名单选代理**，其余直连。
     *
     * <p>JGit 的 {@code Transport} 没有 setProxy，代理只能从连接工厂这一层给。实现
     * {@link HttpConnectionFactory2} 是为了保住 git 协议 v2（只实现基础接口会退回 v0）。
     *
     * <p>⚠️ <b>必须实现的是两个参数的 {@code create(url, proxy)}</b>：JGit 6.10 的
     * {@code TransportHttp} 在构造时取 {@code ProxySelector.getDefault()} 自己先算一遍代理，
     * 再调 {@code factory.create(u, proxy)} —— 默认选择器不知道我们的白名单，传进来的永远是
     * {@code DIRECT}。只实现 {@code create(url)} 是**死代码**（2026-11-18 实测：github 直连超时，
     * 报 {@code connection failed}，日志里看不出任何代理痕迹）。
     */
    private static final class ProxyAwareConnectionFactory implements HttpConnectionFactory2 {

        private final JDKHttpConnectionFactory delegate = new JDKHttpConnectionFactory();
        private final ProxySelector selector;

        private ProxyAwareConnectionFactory(ProxySelector selector) {
            this.selector = selector;
        }

        /**
         * 根据代理配置建立仓库访问所用的 HTTP 连接。
         *
         * @throws IOException 读写过程中发生 I/O 错误
         */
        @Override
        public HttpConnection create(URL url) throws IOException {
            Proxy chosen = proxyFor(url);
            return chosen == null ? delegate.create(url) : delegate.create(url, chosen);
        }

        /**
         * 根据代理配置建立仓库访问所用的 HTTP 连接。
         *
         * @throws IOException 读写过程中发生 I/O 错误
         */
        @Override
        public HttpConnection create(URL url, Proxy proxy) throws IOException {
            // 白名单命中才覆盖 JGit 传进来的（通常是 DIRECT）；没命中就照它说的直连
            Proxy chosen = proxyFor(url);
            if (chosen != null) {
                log.debug("git 出站走代理：{} -> {}", url.getHost(), chosen.address());
            }
            return delegate.create(url, chosen == null ? proxy : chosen);
        }

        @Override
        public GitSession newSession() {
            return delegate.newSession();
        }

        private Proxy proxyFor(URL url) {
            try {
                List<Proxy> found = selector.select(url.toURI());
                if (found == null || found.isEmpty()) {
                    return null;
                }
                Proxy p = found.get(0);
                return p == null || p.type() == Proxy.Type.DIRECT ? null : p;
            } catch (Exception e) {
                return null; // 选择器异常 = 直连（与白名单为空同义）
            }
        }
    }
}

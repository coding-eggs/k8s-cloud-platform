package com.coding.data.models.system;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Date;

/**
 * 一次流水线运行（表 {@code platform_pipeline_run}）。
 *
 * <p>运行与归档见 docs/development/pipeline.md，表结构见 platform-data/src/main/resources/db/install.sql。
 *
 * <p><b>本表是运行历史的唯一来源</b>：集群里的 {@code PipelineRun} 归档后会被删掉
 * （连 TaskRun 与 Pod 一起），所以读历史一律读这里，不读集群（分界线是
 * 「这个 run 归档了没有」）。
 *
 * <p><b>{@link #runName} 是归档幂等键</b>：集群里的 PipelineRun 名，**由平台先生成**
 * （先生成名字 → 幂等键从源头就有，也不会出现「集群里有对象、库里没记录」的孤儿）。
 * 它在库里有**全局唯一索引**（uk_run_name），所以生成时必须带时间戳 + 随机后缀。
 *
 * <p><b>{@link #startTime} / {@link #completionTime} 是字符串</b>：存 Tekton 给的 RFC3339 原文，
 * 便于排查；代价是字符串比较只在格式统一时才等价于时间比较（保留清理那一侧在 Java 里 parse）。
 */
@Schema(description = "流水线运行记录及其构建与部署信息")
@Data
public class PlatformPipelineRun {

    /** ULIDGenerator.generateULID() */
    @Schema(description = "流水线运行记录标识")
    private String id;

    @Schema(description = "流水线标识")
    private String pipelineId;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    /**
     * 触发那一刻的画布 JSON。**只写一次**（触发时），归档回写不碰它。
     *
     * <p>存在的理由：流水线定义**之后还会被改**（改名字、换镜像、删节点），而集群里的
     * {@code PipelineRun} 归档后就被删了。没有这一份，历史运行详情画出来的是**今天的**流水线 ——
     * 用户看到的名字与当年跑的对不上（2026-10-15 加）。
     */
    @Schema(description = "触发那一刻的画布 JSON")
    private String canvasJson;

    /** 集群里的 PipelineRun 名；**全局唯一**（归档幂等键） */
    @Schema(description = "集群里的 PipelineRun 名；全局唯一（归档幂等键）")
    private String runName;

    /** RUNNING / SUCCEEDED / FAILED / CANCELLED / TIMEOUT */
    @Schema(description = "状态（RUNNING / SUCCEEDED / FAILED / CANCELLED / TIMEOUT）")
    private String status;

    @Schema(description = "原因说明")
    private String reason;

    @Schema(description = "运行触发人")
    private String triggeredBy;

    /** RFC3339 原文 */
    @Schema(description = "RFC3339 原文")
    private String startTime;

    /** RFC3339 原文 */
    @Schema(description = "RFC3339 原文")
    private String completionTime;

    /** 每个节点的状态与耗时（画布节点 id → 状态），归档时抓下来的快照 */
    @Schema(description = "每个节点的状态与耗时（画布节点 id → 状态），归档时抓下来的快照")
    private String stepsJson;
    @Schema(description = "构建产物 JSON")
    private String artifactsJson;
    @Schema(description = "租户标识")
    private String tenantId;

    /**
     * 本次运行各 git 节点解析出的源码信息（JSON 数组，见 platform-api 的
     * {@code PipelineSourceRefDTO}）：repo / 分支或标签 / 实际 commit sha / 提交标题 /
     * 基线 sha。触发时写入，归档时用实际检出的 Git 提交补充标题和正文。
     *
     * <p>为什么必须落库：归档会把集群里的 PipelineRun / TaskRun / Pod 全删掉，而
     * 「这次到底构建了哪个 commit」「上次成功运行用的是哪个」只有这一份能留住的记录。
     * 预览的「先看后跑」也是靠它把预览到的 sha 钉进运行（pin）并事后追溯。
     */
    @Schema(description = "本次运行各 Git 节点解析出的源码信息（JSON 数组）")
    private String sourceJson;

    /** 本次显式提交的覆盖值。实际生效的配置同时保存在 canvasJson 里。 */
    @Schema(description = "本次显式提交的覆盖值")
    private String parametersJson;

    /** 构建和应用发布是两个独立的状态。未请求自动发布时，这三列均为空。 */
    @Schema(description = "构建和应用发布是两个独立的状态")
    private String deployStatus;
    @Schema(description = "部署结果说明")
    private String deployMessage;
    @Schema(description = "部署执行记录标识")
    private Long deployExecutionId;

    /**
     * 归档那一刻抓下来的 {@code PipelineRun} YAML。**只写一次**（归档时），之后不再变。
     *
     * <p>为什么必须在那一刻抓：同一时刻 k8s-server 就把集群里的对象删了，
     * 而「当年跑的到底是什么」只有那一瞬间能拿到。事后想补，只能拿画布重渲染 ——
     * 那对引用了连接的流水线根本渲染不出来（节点拒绝在没有凭据的情况下渲染），
     * 而且会画出一份**当年没跑过**的东西。运行详情的 YAML 就是从这里读的（2026-10-15 加）。
     */
    @Schema(description = "归档时的 PipelineRun YAML")
    private String runYaml;

    /** 重试来源运行 id；NULL = 首跑。 */
    @Schema(description = "重试来源运行 id；NULL = 首跑")
    private String parentRunId;

    /** 同一条重试链的第几次尝试；首跑 = 1。 */
    @Schema(description = "同一条重试链的第几次尝试；首跑 = 1")
    private Integer attemptNo;

    /** 用户点的那个断点（画布节点 id）。范围不存这里 —— 由 steps_json 与画布共同还原。 */
    @Schema(description = "用户点的那个断点（画布节点 id）")
    private String retryFromNode;

    /** 本次运行**实际不跑**的节点集合（JSON 数组，闭包展开后）。首跑与重试各一份。 */
    @Schema(description = "本次运行实际不跑的节点集合（JSON 数组，闭包展开后）")
    private String maskedNodesJson;

    /** 重试时沿用的节点（JSON 数组，父运行里已成功）。首跑为 NULL。 */
    @Schema(description = "重试时沿用的节点（JSON 数组，父运行里已成功）")
    private String reusedNodesJson;

    /** 本次运行（链）使用的共享工作区 PVC 名。成功即删；失败保留到 TTL。 */
    @Schema(description = "本次运行（链）使用的共享工作区 PVC 名")
    private String workspacePvc;

    @Schema(description = "创建时间")
    private Date createdAt;
}

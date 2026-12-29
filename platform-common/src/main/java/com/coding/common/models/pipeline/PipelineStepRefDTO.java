package com.coding.common.models.pipeline;

import io.swagger.v3.oas.annotations.media.Schema;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/**
 * 一条运行里**一个节点**在集群上的落点。归档要按它去取日志（spec §4.4）。
 *
 * <p>⚠️ <b>「run → TaskRun → Pod → 容器」这套解析在 k8s-server 侧做</b>
 * （spec §7 的改定块）：platform-api 不依赖 k8s-core/fabric8，不该知道 Tekton 的结构。
 * 所以这里回的是**已经解析好的落点**，platform-api 拿着 {@code podName} + {@code containers}
 * 去走既有的 Pod 日志通道 —— 那条通道本来就在（spec §4.4：不用新写日志通道）。
 *
 * @param nodeName   画布上的节点 id（= Tekton 的 PipelineTask 名 = 那个 TaskRun 名）
 * @param status     RUNNING / SUCCEEDED / FAILED / CANCELLED / TIMEOUT / SKIPPED。
 *                   ⚠️ {@code SKIPPED} = <b>这个节点根本没跑</b>（上游没成功被级联跳过、
 *                   或收尾节点的执行时机不满足）—— Tekton 对跳过的 PipelineTask **不建 TaskRun**，
 *                   所以它来自 {@code status.skippedTasks[]} 而不是 TaskRun（2026-10-16 补：
 *                   在那之前运行详情里这些节点连状态都没有，看起来像"凭空不见了"）
 * @param podName    跑这个节点的 Pod；**还没起来时为 null**（那就没有日志可抓）。
 *                   跳过的节点**永远是 null** —— 它没有 Pod，也没有日志
 * @param containers Pod 里属于这个节点的容器名（每个 step 一个容器）；跳过的节点是空列表
 * @param message    Tekton 对这个节点的解释：失败时是 TaskRun condition 的 message，
 *                   **跳过时是跳过原因**（{@code Parent Tasks had failed} /
 *                   {@code When Expressions evaluated to false} 这类原话）；
 *                   没失败 / 没跳过 / Tekton 没给就是 null
 *                   （2026-10-15 加：真跑失败后运行历史里只有顶层那句 {@code Failed}，
 *                   对排障毫无信息量，真因就在这一层）
 * @param artifact 构建的镜像产物
 * @param gitCommit 源码提交信息
 */
@Schema(description = "流水线节点对应的 Pod、容器、执行状态与构建产物")
public record PipelineStepRefDTO(
        @Schema(description = "画布上的节点 id（= Tekton 的 PipelineTask 名 = 那个 TaskRun 名）") String nodeName,
        @Schema(description = "节点执行状态") String status,
        @Schema(description = "跑这个节点的 Pod；还没起来时为 null（那就没有日志可抓）") String podName,
        @Schema(description = "Pod 里属于这个节点的容器名（每个 step 一个容器）；跳过的节点是空列表") List<String> containers,
        @Schema(description = "Tekton 返回的节点执行状态说明") String message,
        @Schema(description = "构建的镜像产物") PipelineImageArtifact artifact,
                                 @JsonIgnore PipelineGitCommit gitCommit) {
    /**
     * 记录节点的日志位置和镜像产物，省略 Git 提交信息。
     *
     * @param nodeName 流水线节点名称
     * @param status 节点执行状态
     * @param podName 日志所在的 Pod，节点未启动或被跳过时可为空
     * @param containers 待读取日志的容器名列表
     * @param message Tekton 返回的状态说明，如失败或跳过原因
     * @param artifact 节点构建的镜像产物
     */
    public PipelineStepRefDTO(String nodeName, String status, String podName, List<String> containers,
                              String message, PipelineImageArtifact artifact) {
        this(nodeName, status, podName, containers, message, artifact, null);
    }

    /**
     * 仅记录节点状态和日志位置，镜像产物与 Git 提交信息均留空。
     *
     * @param nodeName 流水线节点名称
     * @param status 节点执行状态
     * @param podName 日志所在的 Pod，节点未启动或被跳过时可为空
     * @param containers 待读取日志的容器名列表
     * @param message Tekton 返回的状态说明，如失败或跳过原因
     */
    public PipelineStepRefDTO(String nodeName, String status, String podName, List<String> containers, String message) {
        this(nodeName, status, podName, containers, message, null);
    }
}

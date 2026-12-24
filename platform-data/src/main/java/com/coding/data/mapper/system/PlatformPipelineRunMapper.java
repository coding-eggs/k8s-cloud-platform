package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformPipelineRun;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 流水线运行记录的读写（表 {@code platform_pipeline_run}）。
 *
 */
@Repository
public interface PlatformPipelineRunMapper {

    /**
     * 写入一条流水线运行记录。
     *
     * @param r 流水线运行记录
     * @return 受影响的行数
     */
    int insert(PlatformPipelineRun r);

    /** 归档时更新终态、耗时、源码提交信息与构建结果，保留运行身份和画布。 */
    int update(PlatformPipelineRun r);

    /**
     * 查询需要继续处理自动部署的流水线运行记录。
     *
     * @return 符合条件的记录列表
     */
    List<PlatformPipelineRun> listPendingDeployments();

    /**
     * 仅当部署状态符合预期时更新状态、消息和执行 ID。
     *
     * @param id 记录 ID
     * @param expected 预期的当前部署状态
     * @param status 部署状态
     * @param message 结果说明
     * @param executionId 发布执行 ID
     * @return 更新行数，部署状态不匹配时为零
     */
    int updateDeployment(@Param("id") String id, @Param("expected") String expected,
                         @Param("status") String status, @Param("message") String message,
                         @Param("executionId") Long executionId);

    /**
     * 按 ID 删除流水线运行记录。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") String id);

    /**
     * 检查运行记录是否仍引用指定空间的工作区 PVC。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @param workspacePvc 工作区持久卷声明名称
     * @return 是否仍有运行引用该工作区
     */
    boolean hasWorkspaceReference(@Param("clusterId") String clusterId,
                                  @Param("namespace") String namespace,
                                  @Param("workspacePvc") String workspacePvc);

    /**
     * 按 ID 查询流水线运行记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformPipelineRun selectById(@Param("id") String id);

    /** 按运行名读取详情。 */
    PlatformPipelineRun selectByRunName(@Param("runName") String runName);

    /** 按 uk_run_name 锁定运行并读取 id、状态，供归档和登记重试引用使用。 */
    PlatformPipelineRun lockForArchive(@Param("runName") String runName);

    /** 运行历史（新→旧）。**只读库** —— 集群里的对象归档后已经删了。
     *  ⚠️ **不带 {@code canvas_json} / {@code run_yaml} 两个大字段**（列表几十条，不该每条都背着
     *  画布与 YAML）；要看它们走 {@link #selectByRunName}。 */
    List<PlatformPipelineRun> listByPipeline(@Param("pipelineId") String pipelineId,
                                             @Param("clusterId") String clusterId,
                                             @Param("namespace") String namespace);

    /**
     * 最近的几次**成功**运行（按开始时间倒序）—— 「源码预览」找基线的唯一入口。
     *
     * <p>只取几列（含 {@code source_json}），不带画布与 YAML：传 {@code limit} 把范围卡死，
     * 调用方在 Java 里找「同一条流水线里最近一次留下了该 git 节点 sha 的成功运行」。
     */
    List<PlatformPipelineRun> listRecentSucceeded(@Param("pipelineId") String pipelineId,
                                                  @Param("limit") int limit);

    /** 应用发布按镜像摘要批量筛选归档。结果仍须按同一个产物中的完整镜像、摘要和上游提交核对。 */
    List<PlatformPipelineRun> listArtifactSources(@Param("tenantId") String tenantId,
                                                  @Param("clusterId") String clusterId,
                                                  @Param("namespace") String namespace,
                                                  @Param("digests") List<String> digests);

    /** 全部（跨命名空间/流水线）。保留清理与启动对账用 */
    List<PlatformPipelineRun> listAll();

    /**
     * 所有**仍标记为 RUNNING** 的行 —— 孤儿对账的候选。
     *
     * <p>⚠️ 常态下只有 0~1 条：平台判超时的上限是 30 分钟，正常运行不会在里面久留。
     * 对账器拿它逐条去集群里核对对象是否还活着。
     */
    List<PlatformPipelineRun> listRunning();

    /**
     * 把一条「集群对象已经不在」的运行结案（{@code FAILED}）。
     *
     * <p>⚠️ **只写这三列**，且 {@code where} 带着 {@code status = 'RUNNING'}：
     * 一来幂等（重投/对账重复调用只生效一次），二来绝不会拿空值盖掉已经归档的
     * {@code steps_json} / {@code run_yaml}（通用的 {@link #update} 会把它们一起写成 null）。
     *
     * @return 受影响行数；0 = 这行已经结过案，不归它管了
     */
    int markLost(@Param("runName") String runName,
                 @Param("reason") String reason,
                 @Param("completionTime") String completionTime);

    /**
     * 正在跑的运行占用的工作区 PVC 名（去重）。
     *
     * <p>⚠️ 「待重试工作区」的列表与清理都要把它们排除 —— 工作区在运行**创建时**就存在，
     * 不过滤的话在途运行的卷会被当成「失败残留」删掉。链上的子运行共用父运行那一块，所以去重。
     */
    List<String> selectRunningWorkspacePvcs(@Param("clusterId") String clusterId,
                                            @Param("namespace") String namespace);

    /**
     * 保留清理的候选：{@code completion_time} 早于 cutoff 的。
     *
     * <p>⚠️ <b>这是字符串比较</b>（该列是 varchar，存 Tekton 的 RFC3339 原文）。
     * 它成立的前提是「所有值都是 UTC、都是 {@code Z} 结尾、都不带小数秒」——
     * Tekton 的 metav1.Time 正是这样序列化的。cutoff 也必须是同格式
     * （{@code Instant.toString()} 就是），否则比出来的是字典序而不是时间序。
     * 未终结（completion_time 为 null）的行**不在候选里** —— 它们还在跑。
     */
    List<PlatformPipelineRun> selectCompletedBefore(@Param("cutoff") String cutoff);

    /** 批量删（连带删日志靠代码，本仓不加外键） */
    int deleteByIds(@Param("ids") List<String> ids);
}

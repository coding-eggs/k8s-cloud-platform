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

    /**
     * 归档时更新运行状态、原因、起止时间、步骤、源码、产物及运行 YAML，保留运行身份和画布。
     *
     * @param r 携带运行记录 ID 及归档结果的运行记录
     * @return 受影响的运行行数
     */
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

    /**
     * 按运行名称读取详情，排除已标记命名空间回收的运行。
     *
     * @param runName 流水线运行名称
     * @return 匹配的运行记录，未找到时为 {@code null}
     */
    PlatformPipelineRun selectByRunName(@Param("runName") String runName);

    /**
     * 按唯一运行名称锁定记录，供归档和登记重试引用使用。
     *
     * @param runName 流水线运行名称
     * @return 只含 ID、状态、画布和源码信息的记录，未找到时为 {@code null}
     */
    PlatformPipelineRun lockForArchive(@Param("runName") String runName);

    /**
     * 运行历史（新→旧）。**只读库** —— 集群里的对象归档后已经删了。
     *  ⚠️ **不带 {@code canvas_json} / {@code run_yaml} 两个大字段**（列表几十条，不该每条都背着
     *  画布与 YAML）；要看它们走 {@link #selectByRunName}。
     *
     * @param pipelineId 流水线 ID
     * @param clusterId 流水线所属集群 ID
     * @param namespace 流水线所在命名空间
     * @return 按创建时间倒序排列的运行摘要，排除已标记命名空间回收的记录
     */
    List<PlatformPipelineRun> listByPipeline(@Param("pipelineId") String pipelineId,
                                             @Param("clusterId") String clusterId,
                                             @Param("namespace") String namespace);

    /**
     * 最近的几次**成功**运行（按开始时间倒序）—— 「源码预览」找基线的唯一入口。
     *
     * <p>只取几列（含 {@code source_json}），不带画布与 YAML：传 {@code limit} 把范围卡死，
     * 调用方在 Java 里找「同一条流水线里最近一次留下了该 git 节点 sha 的成功运行」。
     *
     * @param pipelineId 流水线 ID
     * @param limit 最多返回的成功运行条数
     * @return 按开始时间倒序排列的成功运行及源码信息
     */
    List<PlatformPipelineRun> listRecentSucceeded(@Param("pipelineId") String pipelineId,
                                                  @Param("limit") int limit);

    /**
     * 按产物 JSON 中的镜像摘要筛选成功运行。调用方还须核对同一产物的完整镜像、摘要与上游提交。
     *
     * @param tenantId 租户 ID，为 {@code null} 时只匹配租户列为空的运行
     * @param clusterId 集群 ID
     * @param namespace 运行所在命名空间
     * @param digests 候选镜像摘要列表，为 {@code null} 或空列表时无结果
     * @return 按创建时间倒序排列、产物中包含任一候选摘要的成功运行记录
     */
    List<PlatformPipelineRun> listArtifactSources(@Param("tenantId") String tenantId,
                                                  @Param("clusterId") String clusterId,
                                                  @Param("namespace") String namespace,
                                                  @Param("digests") List<String> digests);

    /**
     * 跨命名空间和流水线查询运行摘要，排除已标记命名空间回收的记录。
     *
     * @return 所有符合条件的运行摘要，不含画布及运行 YAML
     */
    List<PlatformPipelineRun> listAll();

    /**
     * 所有**仍标记为 RUNNING** 的行 —— 孤儿对账的候选。
     *
     * <p>⚠️ 常态下只有 0~1 条：平台判超时的上限是 30 分钟，正常运行不会在里面久留。
     * 对账器拿它逐条去集群里核对对象是否还活着。
     *
     * @return 数据库中仍处于 RUNNING 状态的运行摘要
     */
    List<PlatformPipelineRun> listRunning();

    /**
     * 把一条「集群对象已经不在」的运行结案（{@code FAILED}）。
     *
     * <p>⚠️ **只写这三列**，且 {@code where} 带着 {@code status = 'RUNNING'}：
     * 一来幂等（重投/对账重复调用只生效一次），二来绝不会拿空值盖掉已经归档的
     * {@code steps_json} / {@code run_yaml}（通用的 {@link #update} 会把它们一起写成 null）。
     *
     * @param runName 集群中已找不到对应对象的流水线运行名称
     * @param reason 记录到运行表的失败原因
     * @param completionTime 结案时间，使用 UTC 的 RFC 3339 时间字符串
     * @return 更新的运行行数，未匹配到仍在运行的记录时为 0
     */
    int markLost(@Param("runName") String runName,
                 @Param("reason") String reason,
                 @Param("completionTime") String completionTime);

    /**
     * 正在跑的运行占用的工作区 PVC 名（去重）。
     *
     * <p>⚠️ 「待重试工作区」的列表与清理都要把它们排除 —— 工作区在运行**创建时**就存在，
     * 不过滤的话在途运行的卷会被当成「失败残留」删掉。链上的子运行共用父运行那一块，所以去重。
     *
     * @param clusterId 集群 ID
     * @param namespace 工作区所在命名空间
     * @return 指定范围内 RUNNING 记录引用的非空工作区 PVC 名称，按名称去重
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
     *
     * @param cutoff 保留清理的截止时间，按 UTC 时间字符串比较，不含该时刻
     * @return 截止时间前已完成且部署状态既非 WAITING 也非 DEPLOYING 的运行摘要
     */
    List<PlatformPipelineRun> selectCompletedBefore(@Param("cutoff") String cutoff);

    /**
     * 批量删除运行记录。关联日志由调用方先行清理。
     *
     * @param ids 待删除的运行记录 ID 列表，不能为空
     * @return 删除的运行记录行数
     */
    int deleteByIds(@Param("ids") List<String> ids);
}

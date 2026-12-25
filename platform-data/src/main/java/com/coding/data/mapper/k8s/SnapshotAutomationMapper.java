package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

/** 通过 MyBatis 映射访问快照计划与运行记录。 */
@Repository
public interface SnapshotAutomationMapper {
    /**
     * 新增定时快照计划。
     *
     * @param plan 快照计划
     */
    void insertPlan(SnapshotPlan plan);

    /**
     * 按空间分配 ID 查询快照计划。
     *
     * @param allocation 空间分配 ID
     * @return 符合条件的记录列表
     */
    List<SnapshotPlan> plans(String allocation);

    /**
     * 按计划时间列出已到期且未暂停的计划 ID。
     *
     * @param now 当前时间
     * @return 符合条件的记录列表
     */
    List<String> due(long now);

    /**
     * 锁定并读取指定快照计划。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    SnapshotPlan lockPlan(String id);

    /**
     * 更新快照计划的调度信息。
     *
     * @param plan 快照计划
     */
    void schedule(SnapshotPlan plan);

    /**
     * 写入快照任务运行记录。
     *
     * @param run 运行记录
     */
    void insertRun(SnapshotRun run);

    /**
     * 查询指定空间分配下的快照运行历史。
     *
     * @param allocation 空间分配 ID
     * @return 符合条件的记录列表
     */
    List<SnapshotRun> history(String allocation);

    /**
     * 查询待处理或仍需清理的运行 ID。
     *
     * @return 符合条件的记录列表
     */
    List<String> work();

    /**
     * 锁定并读取指定快照运行记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    SnapshotRun lockRun(String id);

    /**
     * 保存快照任务的状态与清理进度。
     *
     * @param run 运行记录
     */
    void progress(SnapshotRun run);

    /**
     * 按计划时间倒序查询成功且尚未退役的快照运行记录。
     *
     * @param planId 快照计划 ID
     * @return 符合条件的记录列表
     */
    List<SnapshotRun> retained(String planId);

    /**
     * 统计同一分配和快照下待处理或未完成清理的验证任务。
     *
     * @param snapshot 快照数据
     * @return 匹配的验证任务数
     */
    int verifying(SnapshotRun snapshot);

    /**
     * 将快照运行记录标记为已退役。
     *
     * @param id 记录 ID
     */
    void retire(String id);

    /**
     * 查询等待发送通知的运行 ID。
     *
     * @return 符合条件的记录列表
     */
    List<String> notices();

    /**
     * 将待通知记录从 PENDING 改为 SENDING。
     *
     * @param id 记录 ID
     * @return 成功领取的记录数，状态已变化时为零
     */
    int claimNotice(String id);

    /**
     * 保存通知状态和错误信息。
     *
     * @param id 记录 ID
     * @param state 目标状态
     * @param error 错误信息
     */
    void noticeResult(@Param("id") String id,@Param("state") String state,@Param("error") String error);
}

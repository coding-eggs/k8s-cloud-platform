package com.coding.data.mapper.system;

import com.coding.data.models.system.WorkerRegistration;
import org.springframework.stereotype.Repository;
import java.util.List;

/** 通过 MyBatis 映射访问工作节点扩容记录。 */
@Repository
public interface WorkerExpansionMapper {
    /**
     * 记录扩容任务和集群基线。
     *
     * @param job 扩容任务记录
     */
    void addJob(WorkerRegistration job);

    /**
     * 记录扩容任务的目标节点。
     *
     * @param worker 扩容节点记录
     */
    void addHost(WorkerRegistration worker);

    /**
     * 查询集群的节点扩容历史。
     *
     * @param clusterId 集群 ID
     * @return 符合条件的记录列表
     */
    List<WorkerRegistration> history(String clusterId);

    /**
     * 查询扩容任务关联的节点。
     *
     * @param jobId 扩容任务 ID
     * @return 符合条件的记录列表
     */
    List<WorkerRegistration> workers(String jobId);

    /**
     * 按任务 ID 查询并锁定扩容任务。
     *
     * @param jobId 扩容任务 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    WorkerRegistration lockJob(String jobId);

    /**
     * 查询存在等待或已注册节点且上次检查早于指定时间的任务 ID。
     *
     * @param before 上次检查时间的上界
     * @return 符合条件的记录列表
     */
    List<String> due(long before);

    /**
     * 更新扩容节点的注册进度。
     *
     * @param worker 扩容节点记录
     */
    void updateHost(WorkerRegistration worker);

    /**
     * 更新扩容任务的检查时间、截止时间和错误信息。
     *
     * @param job 扩容任务记录
     */
    void checked(WorkerRegistration job);
}

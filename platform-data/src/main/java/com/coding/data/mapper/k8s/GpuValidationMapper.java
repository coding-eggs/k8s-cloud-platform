package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.GpuValidationRun;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

/** 通过 MyBatis 映射访问 GPU 验收记录。 */
@Repository
public interface GpuValidationMapper {
    /**
     * 列出已启用且未删除的集群 ID。
     *
     * @return 符合条件的记录列表
     */
    List<String> enabledClusters();

    // Held only around short SQL decisions (manual retest, attempt numbering and cluster concurrency).
    /**
     * 锁定启用中的集群记录。
     *
     * @param cluster 集群 ID
     * @return 被锁定的集群 ID
     */
    String lockCluster(String cluster);

    /**
     * 查询指定集群和验证分组最近一次尝试。
     *
     * @param cluster 集群 ID
     * @param groupKey 验证分组键
     * @return 匹配的记录，未找到时为 {@code null}
     */
    GpuValidationRun latest(@Param("cluster") String cluster,@Param("groupKey") String groupKey);

    /**
     * 查询指定集群各验证分组的最后一次尝试。
     *
     * @param cluster 集群 ID
     * @return 符合条件的记录列表
     */
    List<GpuValidationRun> latestForCluster(String cluster);

    /**
     * 列出运行中或仍需清理的 GPU 验证任务。
     *
     * @param cluster 集群 ID
     * @return 符合条件的记录列表
     */
    List<GpuValidationRun> work(String cluster);

    /**
     * 按尝试次数倒序查询验证分组的历史记录。
     *
     * @param cluster 集群 ID
     * @param key 验证分组键
     * @return 符合条件的记录列表
     */
    List<GpuValidationRun> history(@Param("cluster") String cluster, @Param("key") String key);

    /**
     * 读取指定集群中验证任务的归档日志。
     *
     * @param cluster 集群 ID
     * @param id 记录 ID
     * @return 归档日志文本
     */
    String archivedLog(@Param("cluster") String cluster,@Param("id") String id);

    /**
     * 按 ID 查询并锁定GPU 验证记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    GpuValidationRun lock(String id);

    /**
     * 写入一条GPU 验证记录。
     *
     * @param run 运行记录
     */
    void insert(GpuValidationRun run);

    /**
     * 更新 GPU 验证任务的执行信息。
     *
     * @param run 运行记录
     */
    void save(GpuValidationRun run);
}

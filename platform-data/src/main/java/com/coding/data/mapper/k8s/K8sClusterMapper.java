package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.K8sCluster;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 通过 MyBatis 映射访问集群连接记录。 */
@Repository
public interface K8sClusterMapper {
    /**
     * 按主键删除集群。
     *
     * @param clusterId 集群 ID
     * @return 受影响的行数
     */
    int deleteByPrimaryKey(String clusterId);

    /**
     * 写入一条集群。
     *
     * @param record 集群记录
     * @return 受影响的行数
     */
    int insert(K8sCluster record);

    /**
     * 仅写入集群中非空的字段。
     *
     * @param record 集群记录
     * @return 受影响的行数
     */
    int insertSelective(K8sCluster record);

    /**
     * 按主键查询集群。
     *
     * @param clusterId 集群 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    K8sCluster selectByPrimaryKey(@Param("clusterId") String clusterId);

    /**
     * 读取未删除集群的启用状态、集群画像和连接配置版本，不读取凭据。
     *
     * @param clusterId 集群 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    K8sCluster selectConnectionState(@Param("clusterId") String clusterId);

    /**
     * 不加行锁读取当前连接版本和探测快照，供缓存校验使用。
     *
     * @param clusterId 集群 ID
     * @return 已启用且未删除的集群快照，不可用时为 {@code null}
     */
    K8sCluster selectProbedVersions(@Param("clusterId") String clusterId);

    /**
     * 锁定集群并读取版本探测结果。
     *
     * @param clusterId 集群 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    K8sCluster lockProbedVersions(@Param("clusterId") String clusterId);

    /**
     * 连接配置版本仍匹配时保存探测快照。
     *
     * @param clusterId 集群 ID
     * @param revision 版本号
     * @param snapshot 快照数据
     * @return 受影响的行数
     */
    int saveProbedVersions(@Param("clusterId") String clusterId, @Param("revision") long revision,
                           @Param("snapshot") String snapshot);

    /**
     * 按主键更新集群中非空的字段。
     *
     * @param record 集群记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(K8sCluster record);

    /**
     * 按主键更新集群的映射字段。
     *
     * @param record 集群记录
     * @return 受影响的行数
     */
    int updateByPrimaryKey(K8sCluster record);

    /**
     * 查询集群列表。
     *
     * @return 符合条件的记录列表
     */
    List<K8sCluster> listAll();

    /**
     * 仅读取管理集群标识，不加载其他集群凭据。
     *
     * @return 已启用且未删除的管理集群标识，未找到时返回 {@code null}
     */
    String activeManagementId();

    /**
     * 某画像的集群数量（创建/编辑时保证 MANAGEMENT 全局唯一）
     *
     * @param clusterRole 集群画像，例如 {@code MANAGEMENT}
     * @return 匹配该画像且未删除的集群总数，包含已停用集群
     */
    int countByRole(@Param("clusterRole") String clusterRole);

    /**
     * 判断其他集群是否在指定时间窗口内使用相同的指标集群名，区分大小写。
     *
     * @param clusterId 集群 ID
     * @param clusterName 集群名称
     * @param windowStart 统计窗口起点
     * @return 是否存在同名集群
     */
    boolean hasOverlappingMetricName(@Param("clusterId") String clusterId, @Param("clusterName") String clusterName,
                                     @Param("windowStart") Date windowStart);

    /**
     * 集群生命周期变更的行锁，仅限事务内使用。
     *
     * @param id 要加行锁的集群标识
     * @return 锁定的集群标识，集群记录不存在时返回 {@code null}
     */
    String lockLifecycle(@Param("id") String id);

}

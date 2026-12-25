package com.coding.data.mapper.auth;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.PlatformTenantNamespace;
import org.apache.ibatis.annotations.Param;
import java.util.List;

/** 通过 MyBatis 映射访问命名空间申请和回收记录。 */
public interface NamespaceRequestMapper {
    /**
     * 命名空间回收队列中的查询记录。
     *
     * @param id 分配记录标识
     * @param tenantId 租户标识
     * @param tenantName 租户名称
     * @param clusterId 集群标识
     * @param clusterName 集群名称
     * @param namespace 命名空间名称
     * @param expiresAt 到期时间
     * @param lifecycle 生命周期阶段
     * @param lifecycleError 生命周期处理错误
     * @param lifecycleAttemptAt 最近一次处理尝试时间
     * @param requested 是否存在对应的命名空间申请记录
     */
    @Schema(description = "命名空间回收队列中的分配记录与处理状态")
    record RecoveryRow(
            @Schema(description = "分配记录标识") String id,
            @Schema(description = "租户标识") String tenantId,
            @Schema(description = "租户名称") String tenantName,
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "集群名称") String clusterName,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "到期时间") Long expiresAt,
            @Schema(description = "生命周期阶段") String lifecycle,
            @Schema(description = "生命周期处理错误") String lifecycleError,
            @Schema(description = "最近一次处理尝试时间") Long lifecycleAttemptAt,
            @Schema(description = "是否存在对应的命名空间申请记录") boolean requested) {}

    /**
     * 查询命名空间回收队列及关联的集群、租户信息。
     *
     * @return 符合条件的记录列表
     */
    List<RecoveryRow> recoveryQueue();

    /**
     * 申请可选的集群标识与名称。
     *
     * @param clusterId 集群标识
     * @param clusterName 集群名称
     */
    @Schema(description = "命名空间申请可选的集群标识与名称")
    record ClusterChoice(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "集群名称") String clusterName) {}

    /**
     * 按名称和 ID 列出已启用且未删除的集群。
     *
     * @return 符合条件的记录列表
     */
    List<ClusterChoice> clusterChoices();

    /**
     * 查询未来七天内到期的活跃分配，可按租户筛选。
     *
     * @param tenant 租户 ID，未指定时查询所有租户
     * @return 符合条件的记录列表
     */
    List<PlatformTenantNamespace> soon(@Param("tenant") String tenant);

    /**
     * 登记到期提醒，重复记录不再插入。
     *
     * @param allocation 空间分配 ID
     * @param until 到期时间
     * @param days 距到期的天数
     * @param user 提醒接收人
     * @return 新增的提醒记录数，重复时为零
     */
    int deliver(@Param("allocation") String allocation, @Param("until") long until, @Param("days") int days, @Param("user") String user);

    /**
     * 锁定已启用的目标集群。
     *
     * @param id 集群 ID
     * @return 被锁定的集群 ID
     */
    String lockEnabledCluster(String id);

    /**
     * 查找并锁定同一集群和空间下尚待处理的开通申请。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @return 符合条件的申请 ID
     */
    String openInProgress(@Param("clusterId") String clusterId, @Param("namespace") String namespace);

    /**
     * 写入一条命名空间申请。
     *
     * @param row 命名空间申请记录
     * @return 受影响的行数
     */
    int insert(NamespaceRequest row);

    /**
     * 按提交时间倒序查询申请人在该租户内的申请。
     *
     * @param tenantId 租户 ID
     * @param actor 操作人
     * @return 符合条件的记录列表
     */
    List<NamespaceRequest> mine(@Param("tenantId") String tenantId, @Param("actor") String actor);

    /**
     * 查询指定租户的命名空间申请。
     *
     * @param tenantId 租户 ID
     * @return 符合条件的记录列表
     */
    List<NamespaceRequest> list(String tenantId);

    /**
     * 查询审批队列，可限定为待审批、开通中和执行失败的申请。
     *
     * @param pendingOnly 是否仅返回待处理的申请
     * @return 符合条件的记录列表
     */
    List<NamespaceRequest> reviewQueue(@Param("pendingOnly") boolean pendingOnly);

    /**
     * 核实申请记录是否已写入。
     *
     * @param id 记录 ID
     * @return 已存在的申请 ID
     */
    String submitted(String id);

    /**
     * 按 ID 读取申请内容供比对，不加行锁。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    NamespaceRequest findForComparison(String id);

    /**
     * 按 ID 查询并锁定命名空间申请。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    NamespaceRequest lock(String id);

    /**
     * 按申请 ID 写入审批结果。
     *
     * @param row 命名空间申请记录
     * @return 受影响的行数
     */
    int reviewed(NamespaceRequest row);
}

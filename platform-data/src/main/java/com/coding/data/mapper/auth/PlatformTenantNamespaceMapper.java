package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformTenantNamespace;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问租户命名空间分配记录。 */
@Repository
public interface PlatformTenantNamespaceMapper {
    /**
     * 检查命名空间分配的回收影响。仅类别为 {@code BLOCK} 的记录阻止回收，异常中汇总所有阻塞原因。
     *
     * @param row 待回收的命名空间分配记录
     * @throws IllegalStateException 存在阻止回收的资源或依赖
     */
    default void requireDeletable(PlatformTenantNamespace row) {
        List<String> blocked =
                impact(row).stream().filter(i -> "BLOCK".equals(i.category())).map(Impact::detail).toList();
        if (!blocked.isEmpty()) {
            throw new IllegalStateException("暂时无法回收：" + String.join("、", blocked));
        }
    }

    /**
     * 命名空间操作的影响类别及明细。
     *
     * @param category 影响类别
     * @param detail 影响详情
     */
    record Impact(String category, String detail) {}
    /**
     * 查询空间回收涉及的资源以及阻止回收的对象。
     *
     * @param row 命名空间分配记录
     * @return 符合条件的记录列表
     */
    List<Impact> impact(PlatformTenantNamespace row);
    /**
     * 查询接管命名空间时存在冲突的资源。
     *
     * @param row 命名空间分配记录
     * @return 符合条件的记录列表
     */
    List<String> adoptionConflicts(PlatformTenantNamespace row);
    /**
     * 释放该分配下应用和中间件占用的网关端口。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int releasePorts(PlatformTenantNamespace row);
    /**
     * 清理该分配下的应用引用关系。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int removeReferences(PlatformTenantNamespace row);
    /**
     * 删除该分配下的中间件暴露配置。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int removeExposures(PlatformTenantNamespace row);
    /**
     * 将相关流水线运行记录标记为命名空间已回收。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int retirePipelineRuns(PlatformTenantNamespace row);
    /**
     * 删除该分配下的流水线。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int removePipelines(PlatformTenantNamespace row);
    /**
     * 清理该分配关联的快照计划。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int removePlans(PlatformTenantNamespace row);
    /**
     * 关闭该分配关联的未完成申请。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int closeRequests(PlatformTenantNamespace row);

    /**
     * 用数据库当前时间记录本次分配尝试并清除上次错误。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int attempted(String id);

    /**
     * 为分配失败或长时间停留在分配中的记录申请重试。
     *
     * @param id 记录 ID
     * @param attemptAt 本次尝试的时间戳
     * @return 成功领取的记录数，不满足重试条件时为零
     */
    int claimRetry(@Param("id") String id, @Param("attemptAt") long attemptAt);

    // 超时后可被重试接替。迟到的结果不能覆盖后一次执行或正在回收的状态。
    /**
     * 仅当仍处于本次分配尝试时写入最终状态和错误信息。
     *
     * @param id 记录 ID
     * @param attemptAt 本次尝试的时间戳
     * @param state 目标状态
     * @param error 错误信息
     * @return 更新行数，分配状态或尝试时间已变化时为零
     */
    int finishAllocation(@Param("id") String id, @Param("attemptAt") long attemptAt,
                         @Param("state") String state, @Param("error") String error);

    /**
     * 统计与分配 ID 同号的申请记录。
     *
     * @param id 记录 ID
     * @return 匹配的申请数量
     */
    int fromRequest(String id);

    /**
     * 查询到期或生命周期操作尚待处理的分配 ID。
     *
     * @return 符合条件的记录列表
     */
    List<String> due();
    /**
     * 按分配 ID 和尝试时间记录命名空间 UID。
     *
     * @param id 记录 ID
     * @param uid 命名空间 UID
     * @param attemptAt 本次尝试的时间戳
     * @return 受影响的行数
     */
    int bindUid(@Param("id") String id, @Param("uid") String uid, @Param("attemptAt") long attemptAt);

    /**
     * 回收该分配下的应用。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int retireApplications(PlatformTenantNamespace row);

    /**
     * 回收该分配下的中间件实例。
     *
     * @param row 命名空间分配记录
     * @return 受影响的行数
     */
    int retireMiddleware(PlatformTenantNamespace row);

    /**
     * 按 ID 查询并锁定命名空间分配记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformTenantNamespace lock(@Param("id") String id);

    /**
     * 更新分配的生命周期状态和错误信息。
     *
     * @param id 记录 ID
     * @param state 目标状态
     * @param error 错误信息
     * @return 受影响的行数
     */
    int transition(@Param("id") String id, @Param("state") String state, @Param("error") String error);

    /**
     * 更新分配的到期时间和生命周期状态。
     *
     * @param id 记录 ID
     * @param until 到期时间
     * @param state 目标状态
     * @return 受影响的行数
     */
    int renew(@Param("id") String id, @Param("until") Long until, @Param("state") String state);

    /**
     * 写入一条命名空间分配记录。
     *
     * @param record 命名空间分配记录
     * @return 受影响的行数
     */
    int insert(PlatformTenantNamespace record);

    /**
     * 按主键查询命名空间分配记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformTenantNamespace selectByPrimaryKey(@Param("id") String id);

    /**
     * 按租户、集群和命名空间查找分配记录。
     *
     * @param tenantId 租户 ID
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformTenantNamespace selectByTenantClusterNs(@Param("tenantId") String tenantId,
                                                    @Param("clusterId") String clusterId,
                                                    @Param("namespace") String namespace);

    /**
     * 查询租户的有效分配并附带集群名称。
     *
     * @param tenantId 租户 ID
     * @return 符合条件的记录列表
     */
    List<PlatformTenantNamespace> listActiveByTenant(@Param("tenantId") String tenantId);
    /**
     * 查询集群中的有效分配。
     *
     * @param clusterId 集群 ID
     * @return 符合条件的记录列表
     */
    List<PlatformTenantNamespace> listActiveByCluster(@Param("clusterId") String clusterId);
    /**
     * 列出全部有效分配。
     *
     * @return 符合条件的记录列表
     */
    List<PlatformTenantNamespace> listAllActive();

    /**
     * 含所有生命周期，仅用于分配管理、清理和归属检查。
     *
     * @param tenantId 租户标识
     * @return 该租户全部分配记录，按集群标识和命名空间名称排序
     */
    List<PlatformTenantNamespace> listByTenant(@Param("tenantId") String tenantId);

    /**
     * 空间申请列表专用，权限判断等高频路径不关联集群表。
     *
     * @param tenantId 租户标识
     * @return 该租户全部分配记录，关联不到集群时仍保留记录
     */
    List<PlatformTenantNamespace> listByTenantWithClusterName(@Param("tenantId") String tenantId);

    /**
     * 查询指定集群的命名空间分配记录。
     *
     * @param clusterId 集群 ID
     * @return 符合条件的记录列表
     */
    List<PlatformTenantNamespace> listByCluster(@Param("clusterId") String clusterId);

    /**
     * 查询命名空间分配记录列表。
     *
     * @return 符合条件的记录列表
     */
    List<PlatformTenantNamespace> listAll();

    /**
     * 指定租户及集群内可访问的有效分配。
     *
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @return 按命名空间名称排序的有效分配，要求分配处于 ACTIVE 且未过期，租户和集群均启用且未删除
     */
    List<PlatformTenantNamespace> listByTenantAndCluster(@Param("tenantId") String tenantId,
                                                         @Param("clusterId") String clusterId);

    /**
     * 某集群上某命名空间的分配记录（告警落库时反查归属；可能 0 条、也可能多条 = 分给了多个租户）。
     *
     * @param clusterId 命名空间所在集群标识
     * @param namespace 命名空间名称
     * @return 按租户标识排序的分配记录，不按生命周期或到期时间过滤
     */
    List<PlatformTenantNamespace> selectByClusterAndNs(@Param("clusterId") String clusterId,
                                                       @Param("namespace") String namespace);

    /**
     * 关联表物理删除（平台约定：关联表无软删）
     *
     * @param id 命名空间分配记录主键
     * @return 实际删除的分配记录数
     */
    int deleteByPrimaryKey(@Param("id") String id);

    /**
     * 统计引用某模板的分配数（模板删除保护用）
     *
     * @param roleTemplateId 角色模板标识
     * @return 引用该模板的分配记录总数，包含所有生命周期
     */
    int countByRoleTemplate(@Param("roleTemplateId") String roleTemplateId);
}

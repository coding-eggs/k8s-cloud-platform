package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.system.UserTenantInfo;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问租户记录。 */
@Repository
public interface PlatformTenantMapper {
    /**
     * 锁定已启用且未删除的租户。
     *
     * @param id 记录 ID
     * @return 被锁定的租户 ID
     */
    String lockEnabled(String id);

    /**
     * 锁定未删除的租户。
     *
     * @param id 记录 ID
     * @return 被锁定的租户 ID
     */
    String lockExisting(String id);

    /**
     * 按主键删除租户。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteByPrimaryKey(String id);

    /**
     * 写入一条租户。
     *
     * @param record 租户记录
     * @return 受影响的行数
     */
    int insert(PlatformTenant record);

    /**
     * 仅写入租户中非空的字段。
     *
     * @param record 租户记录
     * @return 受影响的行数
     */
    int insertSelective(PlatformTenant record);

    /**
     * 按主键查询租户。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformTenant selectByPrimaryKey(String id);

    /**
     * 按租户标识（service_account）查询未删除的租户
     *
     * @param serviceAccount 租户的服务账号标识
     * @return 匹配的未删除租户，未找到时返回 {@code null}
     */
    PlatformTenant selectByServiceAccount(@Param("serviceAccount") String serviceAccount);

    /**
     * 按主键更新租户中非空的字段。
     *
     * @param record 租户记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(PlatformTenant record);

    /**
     * 按主键更新租户的映射字段。
     *
     * @param record 租户记录
     * @return 受影响的行数
     */
    int updateByPrimaryKey(PlatformTenant record);

    /**
     * 校验租户在指定集群下是否有命名空间分配
     *
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @return 租户在该集群至少有一条有效的命名空间分配时返回 {@code true}
     */
    boolean hasClusterAccess(@Param("tenantId") String tenantId, @Param("clusterId") String clusterId);

    /**
     * 列出租户有命名空间分配的集群id
     *
     * @param tenantId 租户标识
     * @return 该租户有有效命名空间分配的集群标识，按集群去重
     */
    List<String> listClusterIdsByTenant(@Param("tenantId") String tenantId);

    /**
     * 按用户名和租户 ID 查询用户的租户信息。
     *
     * @param username 用户名
     * @param tenantId 租户 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    UserTenantInfo selectTenantByUser(@Param("username") String username, @Param("tenantId") String tenantId);

    /**
     * 用户所属的未删除租户列表（前端租户切换器数据源，/user/my-tenants）
     *
     * @param userId 用户标识
     * @return 用户加入且未删除的租户，按租户创建时间升序排列
     */
    List<PlatformTenant> listTenantsByUser(@Param("userId") String userId);

    /**
     * 查询租户列表。
     *
     * @return 符合条件的记录列表
     */
    List<PlatformTenant> listAll();

    /**
     * 校验租户在指定集群下是否有权限访问某命名空间
     *
     * @param tenantId 租户标识
     * @param clusterId 命名空间所在集群标识
     * @param namespace 命名空间名称
     * @return 租户在该集群和命名空间有有效分配时返回 {@code true}
     */
    boolean hasNamespaceAccess(@Param("tenantId") String tenantId, @Param("clusterId") String clusterId, @Param("namespace") String namespace);

    /**
     * 反查：这个命名空间归属哪个租户。
     *
     * <p>用途是<b>归属标注</b>（审计 / 列表展示），不是授权 —— 平台侧能不能碰它由身份决定，
     * 不看这张表（见 {@code ResourceAccessResolver}）。未分配给任何租户 → {@code null}，是合法状态。
     *
     * <p>唯一键改成 {@code (cluster_id, namespace)} 之后至多一行；在那之前按
     * {@code create_time, id} 取最早的一条，保证结果确定（与迁移脚本「保留最早」同一口径）。
     *
     * @param clusterId 命名空间所在集群标识
     * @param namespace 命名空间名称
     * @return 最早一条分配记录的租户标识，无分配记录时返回 {@code null}
     */
    String selectTenantIdByClusterAndNs(@Param("clusterId") String clusterId,
                                        @Param("namespace") String namespace);
}
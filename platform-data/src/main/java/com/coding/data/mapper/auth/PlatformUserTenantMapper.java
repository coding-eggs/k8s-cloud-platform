package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformUserTenant;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问租户成员记录。 */
@Repository
public interface PlatformUserTenantMapper {

    /**
     * 与集群 CA 初始化串行，锁内核对成员和角色。
     *
     * @param tenantId 要加行锁的租户标识
     * @return 锁定的租户标识，租户记录不存在时返回 {@code null}
     */
    String lockTenant(@Param("tenantId") String tenantId);

    /**
     * 判断租户是否有命名空间分配记录。
     *
     * @param tenantId 租户 ID
     * @return 是否存在分配记录
     */
    boolean hasAllocations(@Param("tenantId") String tenantId);

    /**
     * 写入一条租户成员关系。
     *
     * @param record 租户成员关系
     * @return 受影响的行数
     */
    int insert(PlatformUserTenant record);

    /**
     * 移除指定用户在该租户的租户成员关系。
     *
     * @param userId 用户 ID
     * @param tenantId 租户 ID
     * @return 受影响的行数
     */
    int deleteByUserAndTenant(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /**
     * 删用户时移出全部租户
     *
     * @param userId 用户标识
     * @return 删除的租户成员关系数
     */
    int deleteByUser(@Param("userId") String userId);

    /**
     * 判断用户和租户之间是否有成员关系。
     *
     * @param userId 用户 ID
     * @param tenantId 租户 ID
     * @return 是否存在成员关系
     */
    boolean exists(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /**
     * 查询用户加入的未删除租户 id 列表
     *
     * @param userId 用户标识
     * @return 用户加入且未删除的租户标识列表
     */
    List<String> selectTenantIdsByUser(@Param("userId") String userId);

    /**
     * 查询指定租户的成员关系。
     *
     * @param tenantId 租户 ID
     * @return 符合条件的记录列表
     */
    List<PlatformUserTenant> selectByTenantId(@Param("tenantId") String tenantId);

    /**
     * 历史成员中仍持有有效平台 admin 角色的用户按平台管理员处理。
     *
     * @param tenantId 目标租户标识
     * @return 存在未持有有效平台 admin 角色的成员时返回 {@code true}
     */
    boolean hasNonAdminMember(@Param("tenantId") String tenantId);

    /**
     * 去重成员数；tenantId 为 null = 全平台
     *
     * @param tenantId 租户标识，传入 {@code null} 时统计所有租户
     * @return 成员关系中按用户标识去重的人数
     */
    long countDistinctUsers(@Param("tenantId") String tenantId);
}

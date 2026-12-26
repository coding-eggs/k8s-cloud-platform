package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformUserTenantRole;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问租户成员角色记录。 */
@Repository
public interface PlatformUserTenantRoleMapper {
    /**
     * 判断用户是否为有效的租户成员。
     *
     * @param userId 用户 ID
     * @param tenantId 租户 ID
     * @return 是否存在对应的成员关系且租户处于启用状态
     */
    boolean activeMember(@Param("userId") String userId, @Param("tenantId") String tenantId);


    /**
     * 判断租户是否已启用且未删除。
     *
     * @param tenantId 租户 ID
     * @return 租户是否已启用且未删除
     */
    boolean enabledTenant(String tenantId);

    /**
     * 写入一条成员角色关联。
     *
     * @param record 成员角色关联记录
     * @return 受影响的行数
     */
    int insert(PlatformUserTenantRole record);

    /**
     * 撤销用户在指定租户下的指定角色。
     *
     * @param userId 用户 ID
     * @param tenantId 租户 ID
     * @param roleId 角色 ID
     * @return 受影响的行数
     */
    int delete(@Param("userId") String userId, @Param("tenantId") String tenantId, @Param("roleId") String roleId);

    /**
     * 移除指定用户在该租户的成员角色关联。
     *
     * @param userId 用户 ID
     * @param tenantId 租户 ID
     * @return 受影响的行数
     */
    int deleteByUserAndTenant(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /**
     * 删用户时收回其在所有租户内的角色
     *
     * @param userId 用户标识
     * @return 从所有租户收回的该用户角色授权记录数
     */
    int deleteByUser(@Param("userId") String userId);

    /**
     * 查询用户在指定租户下的角色关联。
     *
     * @param tenantId 租户 ID
     * @param userId 用户 ID
     * @return 符合条件的记录列表
     */
    List<PlatformUserTenantRole> selectByTenantAndUser(@Param("tenantId") String tenantId, @Param("userId") String userId);

    /**
     * 查询用户在某租户内被授予的角色 id 列表
     *
     * @param userId 用户标识
     * @param tenantId 租户标识
     * @return 该用户在指定租户持有的已启用、未删除的租户域角色标识列表
     */
    List<String> selectRoleIdsByUserAndTenant(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /**
     * 该租户下持指定角色 code 的用户 id（投递引擎用它找默认收件人 = tenant-admin）。
     * 过滤已删/停用的角色，口径同 {@link #selectRoleIdsByUserAndTenant}。
     *
     * @param tenantId 租户标识
     * @param roleCode 要匹配的角色编码
     * @return 该租户内持有对应已启用、未删除角色的用户标识，按用户去重
     */
    List<String> selectUserIdsByTenantAndRoleCode(@Param("tenantId") String tenantId,
                                                  @Param("roleCode") String roleCode);
}

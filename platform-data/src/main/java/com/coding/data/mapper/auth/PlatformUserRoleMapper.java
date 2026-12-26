package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformUserRole;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问用户平台角色记录。 */
@Repository
public interface PlatformUserRoleMapper {

    /**
     * 授予：插入用户↔平台角色行（唯一索引 uk_user_role 兜底重复授予）
     *
     * @param record 待新增的用户与平台角色授权关系
     * @return 插入的授权记录数
     */
    int insert(PlatformUserRole record);

    /**
     * 回收：按用户+角色删除授予行
     *
     * @param userId 用户标识
     * @param roleId 要收回的平台角色标识
     * @return 删除的用户与该角色的关联记录数
     */
    int deleteByUserAndRole(@Param("userId") String userId, @Param("roleId") String roleId);

    /**
     * 删用户时收回其全部平台角色
     *
     * @param userId 用户标识
     * @return 收回的该用户平台角色授权记录数
     */
    int deleteByUser(@Param("userId") String userId);
    /**
     * 查询用户被授予的平台域角色 code 列表（仅启用且未删除的角色）
     *
     * @param userId 用户标识
     * @return 授予该用户且已启用、未删除的平台角色编码列表
     */
    List<String> selectRoleCodesByUser(String userId);

    /**
     * 查询用户被授予的角色 id 列表（仅启用且未删除的角色）
     *
     * @param userId 用户标识
     * @return 授予该用户且已启用、未删除的平台角色标识列表
     */
    List<String> selectRoleIdsByUser(@Param("userId") String userId);

    /**
     * 持某个**平台域**角色 code 的用户 id（告警默认收件人兜底用：平台管理员）。
     *
     * <p>与 {@link PlatformUserTenantRoleMapper#selectUserIdsByTenantAndRoleCode} 分开：
     * 平台角色在 {@code platform_user_role}（无租户维度），租户角色在 {@code platform_user_tenant_role}。
     *
     * @param roleCode 平台角色编码
     * @return 持有该编码对应的已启用、未删除平台角色的用户标识，按用户去重
     */
    List<String> selectUserIdsByRoleCode(@Param("roleCode") String roleCode);
}

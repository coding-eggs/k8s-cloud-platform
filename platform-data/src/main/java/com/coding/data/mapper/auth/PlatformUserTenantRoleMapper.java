package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformUserTenantRole;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PlatformUserTenantRoleMapper {
    @org.apache.ibatis.annotations.Select("""
            SELECT EXISTS(SELECT 1 FROM platform_user_tenant m
            JOIN platform_tenant t ON t.id=m.tenant_id AND t.deleted_at IS NULL AND t.status=1
            WHERE m.user_id=#{userId} AND m.tenant_id=#{tenantId})
            """)
    boolean activeMember(@Param("userId") String userId, @Param("tenantId") String tenantId);


    @org.apache.ibatis.annotations.Select("""
            SELECT EXISTS(SELECT 1 FROM platform_tenant WHERE id=#{tenantId} AND status=1 AND deleted_at IS NULL)
            """)
    boolean enabledTenant(String tenantId);

    int insert(PlatformUserTenantRole record);

    int delete(@Param("userId") String userId, @Param("tenantId") String tenantId, @Param("roleId") String roleId);

    int deleteByUserAndTenant(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /** 删用户时收回其在所有租户内的角色 */
    int deleteByUser(@Param("userId") String userId);

    List<PlatformUserTenantRole> selectByTenantAndUser(@Param("tenantId") String tenantId, @Param("userId") String userId);

    /**
     * 查询用户在某租户内被授予的角色 id 列表
     */
    List<String> selectRoleIdsByUserAndTenant(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /**
     * 该租户下持指定角色 code 的用户 id（投递引擎用它找默认收件人 = tenant-admin）。
     * 过滤已删/停用的角色，口径同 {@link #selectRoleIdsByUserAndTenant}。
     */
    List<String> selectUserIdsByTenantAndRoleCode(@Param("tenantId") String tenantId,
                                                  @Param("roleCode") String roleCode);
}

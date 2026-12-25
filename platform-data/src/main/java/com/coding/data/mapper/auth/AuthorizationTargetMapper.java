package com.coding.data.mapper.auth;

import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

/** Resolve only the views affected by an authorization change, without scanning Redis. */
@Repository
public interface AuthorizationTargetMapper {
    /**
     * 按用户名和租户定位授权目标。
     *
     * @param username 授权目标用户名
     * @param tenantId 租户标识
     */
    record Target(String username, String tenantId) {}

    /**
     * 查询用户 ID 对应的登录名。
     *
     * @param userId 用户 ID
     * @return 登录名
     */
    String username(String userId);

    /**
     * 列出指定租户成员的用户名和租户 ID。
     *
     * @param tenantId 租户 ID
     * @return 符合条件的记录列表
     */
    List<Target> members(String tenantId);

    /**
     * 查询角色持有者，未指定角色时按权限点反查，并对用户名和租户组合去重。
     *
     * @param roleId 角色 ID
     * @param permissionId 权限点 ID
     * @return 符合条件的记录列表
     */
    List<Target> holders(@Param("roleId") String roleId, @Param("permissionId") String permissionId);
}

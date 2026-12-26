package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformRolePermission;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问角色与权限关联记录。 */
@Repository
public interface PlatformRolePermissionMapper {

    /**
     * 写入一条角色权限关联。
     *
     * @param record 角色权限关联记录
     * @return 受影响的行数
     */
    int insert(PlatformRolePermission record);

    /**
     * 删除指定角色的权限关联。
     *
     * @param roleId 角色 ID
     * @return 受影响的行数
     */
    int deleteByRoleId(@Param("roleId") String roleId);

    /**
     * 查询角色关联的权限点 id 列表
     *
     * @param roleId 角色标识
     * @return 角色权限关联表中该角色绑定的权限点标识列表
     */
    List<String> selectPermissionIdsByRoleId(@Param("roleId") String roleId);

    /**
     * 查询角色关联的权限点 code 列表
     *
     * @param roleId 角色标识
     * @return 该角色绑定的未删除权限点编码，按编码去重
     */
    List<String> selectPermissionCodesByRoleId(@Param("roleId") String roleId);

    /**
     * 查询引用某权限点的角色 id 列表
     *
     * @param permissionId 权限点记录主键
     * @return 与该权限点记录关联的角色标识列表
     */
    List<String> selectRoleIdsByPermissionId(@Param("permissionId") String permissionId);
}

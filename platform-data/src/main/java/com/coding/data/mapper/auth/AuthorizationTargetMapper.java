package com.coding.data.mapper.auth;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Repository;
import java.util.List;

/** Resolve only the views affected by an authorization change, without scanning Redis. */
@Repository
public interface AuthorizationTargetMapper {
    record Target(String username, String tenantId) {}

    @Select("SELECT username FROM platform_user WHERE id=#{userId}")
    String username(String userId);

    @Select("""
            SELECT u.username, m.tenant_id AS tenantId FROM platform_user_tenant m
            JOIN platform_user u ON u.id=m.user_id WHERE m.tenant_id=#{tenantId}
            """)
    List<Target> members(String tenantId);

    @Select("""
            <script>
            SELECT DISTINCT u.username, assigned.tenant_id AS tenantId FROM (
                SELECT user_id, NULL AS tenant_id, role_id FROM platform_user_role
                UNION ALL
                SELECT user_id, tenant_id, role_id FROM platform_user_tenant_role
            ) assigned JOIN platform_user u ON u.id=assigned.user_id
            <choose>
              <when test="roleId != null">WHERE assigned.role_id=#{roleId}</when>
              <otherwise>JOIN platform_role_permission rp ON rp.role_id=assigned.role_id WHERE rp.permission_id=#{permissionId}</otherwise>
            </choose>
            </script>
            """)
    List<Target> holders(@Param("roleId") String roleId, @Param("permissionId") String permissionId);
}

package com.coding.data.mapper.auth;

import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

/** Resolve only the views affected by an authorization change, without scanning Redis. */
@Repository
public interface AuthorizationTargetMapper {
    record Target(String username, String tenantId) {}

    String username(String userId);

    List<Target> members(String tenantId);

    List<Target> holders(@Param("roleId") String roleId, @Param("permissionId") String permissionId);
}

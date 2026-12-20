package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformUserTenant;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PlatformUserTenantMapper {

    /** 与集群 CA 初始化串行，锁内核对成员和角色。 */
    @org.apache.ibatis.annotations.Select("SELECT id FROM platform_tenant WHERE id=#{tenantId} FOR UPDATE")
    String lockTenant(@Param("tenantId") String tenantId);

    @org.apache.ibatis.annotations.Select("SELECT EXISTS(SELECT 1 FROM platform_tenant_namespace WHERE tenant_id=#{tenantId})")
    boolean hasAllocations(@Param("tenantId") String tenantId);

    int insert(PlatformUserTenant record);

    int deleteByUserAndTenant(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /** 删用户时移出全部租户 */
    int deleteByUser(@Param("userId") String userId);

    boolean exists(@Param("userId") String userId, @Param("tenantId") String tenantId);

    /**
     * 查询用户加入的未删除租户 id 列表
     */
    List<String> selectTenantIdsByUser(@Param("userId") String userId);

    List<PlatformUserTenant> selectByTenantId(@Param("tenantId") String tenantId);

    /** 历史成员中仍持有有效平台 admin 角色的用户按平台管理员处理。 */
    boolean hasNonAdminMember(@Param("tenantId") String tenantId);

    /** 去重成员数；tenantId 为 null = 全平台 */
    long countDistinctUsers(@Param("tenantId") String tenantId);
}

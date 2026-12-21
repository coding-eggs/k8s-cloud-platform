package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformTenantNamespace;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface PlatformTenantNamespaceMapper {
    default void requireDeletable(PlatformTenantNamespace row) {
        var blocked = impact(row).stream().filter(i -> "BLOCK".equals(i.category())).map(Impact::detail).toList();
        if (!blocked.isEmpty()) throw new IllegalStateException("暂时无法回收：" + String.join("、", blocked));
    }

    record Impact(String category, String detail) {}
    List<Impact> impact(PlatformTenantNamespace row);
    List<String> adoptionConflicts(PlatformTenantNamespace row);
    int releasePorts(PlatformTenantNamespace row);
    int removeReferences(PlatformTenantNamespace row);
    int removeExposures(PlatformTenantNamespace row);
    int retirePipelineRuns(PlatformTenantNamespace row);
    int removePipelines(PlatformTenantNamespace row);
    int removePlans(PlatformTenantNamespace row);
    int closeRequests(PlatformTenantNamespace row);

    @org.apache.ibatis.annotations.Update("UPDATE platform_tenant_namespace SET lifecycle_attempt_at=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0,lifecycle_error=NULL WHERE id=#{id}")
    int attempted(String id);

    @org.apache.ibatis.annotations.Update("""
        UPDATE platform_tenant_namespace SET lifecycle='ALLOCATING',lifecycle_error=NULL,
          lifecycle_attempt_at=#{attemptAt}
        WHERE id=#{id} AND (lifecycle='ALLOCATION_FAILED' OR
          (lifecycle='ALLOCATING' AND lifecycle_attempt_at < UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0-600000))
        """)
    int claimRetry(@Param("id") String id, @Param("attemptAt") long attemptAt);

    // 超时后可被重试接替。迟到的结果不能覆盖后一次执行或正在回收的状态。
    @org.apache.ibatis.annotations.Update("""
        UPDATE platform_tenant_namespace SET lifecycle=#{state}, lifecycle_error=#{error},
          lifecycle_attempt_at=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0
        WHERE id=#{id} AND lifecycle='ALLOCATING' AND lifecycle_attempt_at=#{attemptAt}
        """)
    int finishAllocation(@Param("id") String id, @Param("attemptAt") long attemptAt,
                         @Param("state") String state, @Param("error") String error);

    @org.apache.ibatis.annotations.Select("SELECT COUNT(*) FROM platform_namespace_request WHERE id=#{id}")
    int fromRequest(String id);

    @org.apache.ibatis.annotations.Select("SELECT id FROM platform_tenant_namespace WHERE (lifecycle='ACTIVE' AND expires_at <= UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0) OR lifecycle IN ('STOPPING','DELETING','RESTORING')")
    List<String> due();
    @org.apache.ibatis.annotations.Update("UPDATE platform_tenant_namespace SET namespace_uid=#{uid} WHERE id=#{id} AND lifecycle='ALLOCATING' AND lifecycle_attempt_at=#{attemptAt} AND (namespace_uid IS NULL OR namespace_uid=#{uid})")
    int bindUid(@Param("id") String id, @Param("uid") String uid, @Param("attemptAt") long attemptAt);

    @org.apache.ibatis.annotations.Update("UPDATE platform_application SET deleted_at=NOW(), updated_at=NOW() WHERE namespace_uid=#{namespaceUid} AND allocation_id=#{id} AND tenant_id=#{tenantId} AND cluster_id=#{clusterId} AND namespace=#{namespace} AND deleted_at IS NULL")
    int retireApplications(PlatformTenantNamespace row);

    @org.apache.ibatis.annotations.Update("UPDATE platform_middleware_instance SET deleted_at=NOW(), updated_at=NOW() WHERE allocation_id=#{id} AND tenant_id=#{tenantId} AND cluster_id=#{clusterId} AND namespace=#{namespace} AND deleted_at IS NULL")
    int retireMiddleware(PlatformTenantNamespace row);

    @org.apache.ibatis.annotations.Select("SELECT * FROM platform_tenant_namespace WHERE id=#{id} FOR UPDATE")
    PlatformTenantNamespace lock(@Param("id") String id);

    @org.apache.ibatis.annotations.Update("UPDATE platform_tenant_namespace SET lifecycle=#{state}, lifecycle_error=#{error}, lifecycle_attempt_at=UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0 WHERE id=#{id}")
    int transition(@Param("id") String id, @Param("state") String state, @Param("error") String error);

    @org.apache.ibatis.annotations.Update("UPDATE platform_tenant_namespace SET expires_at=#{until}, lifecycle=#{state}, lifecycle_error=NULL WHERE id=#{id}")
    int renew(@Param("id") String id, @Param("until") Long until, @Param("state") String state);

    int insert(PlatformTenantNamespace record);

    PlatformTenantNamespace selectByPrimaryKey(@Param("id") String id);

    PlatformTenantNamespace selectByTenantClusterNs(@Param("tenantId") String tenantId,
                                                    @Param("clusterId") String clusterId,
                                                    @Param("namespace") String namespace);

    List<PlatformTenantNamespace> listActiveByTenant(@Param("tenantId") String tenantId);
    List<PlatformTenantNamespace> listActiveByCluster(@Param("clusterId") String clusterId);
    List<PlatformTenantNamespace> listAllActive();

    /** 含所有生命周期，仅用于分配管理、清理和归属检查。 */
    List<PlatformTenantNamespace> listByTenant(@Param("tenantId") String tenantId);

    /** 空间申请列表专用，权限判断等高频路径不关联集群表。 */
    List<PlatformTenantNamespace> listByTenantWithClusterName(@Param("tenantId") String tenantId);

    List<PlatformTenantNamespace> listByCluster(@Param("clusterId") String clusterId);

    List<PlatformTenantNamespace> listAll();

    /** 指定租户及集群内可访问的有效分配。 */
    List<PlatformTenantNamespace> listByTenantAndCluster(@Param("tenantId") String tenantId,
                                                         @Param("clusterId") String clusterId);

    /** 某集群上某命名空间的分配记录（告警落库时反查归属；可能 0 条、也可能多条 = 分给了多个租户）。 */
    List<PlatformTenantNamespace> selectByClusterAndNs(@Param("clusterId") String clusterId,
                                                       @Param("namespace") String namespace);

    /**
     * 关联表物理删除（平台约定：关联表无软删）
     */
    int deleteByPrimaryKey(@Param("id") String id);

    /**
     * 统计引用某模板的分配数（模板删除保护用）
     */
    int countByRoleTemplate(@Param("roleTemplateId") String roleTemplateId);
}

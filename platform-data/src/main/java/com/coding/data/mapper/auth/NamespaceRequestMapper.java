package com.coding.data.mapper.auth;

import com.coding.data.models.auth.NamespaceRequest;
import org.apache.ibatis.annotations.*;
import java.util.List;

public interface NamespaceRequestMapper {
    record RecoveryRow(String id, String tenantId, String tenantName, String clusterId, String clusterName,
                       String namespace, Long expiresAt, String lifecycle, String lifecycleError, Long lifecycleAttemptAt, boolean requested) {}

    @Select("""
        SELECT a.id, a.tenant_id, t.name AS tenant_name, a.cluster_id, c.cluster_name,
               a.namespace, a.expires_at, a.lifecycle, a.lifecycle_error, a.lifecycle_attempt_at,
               EXISTS(SELECT 1 FROM platform_namespace_request q WHERE q.id=a.id) AS requested
        FROM platform_tenant_namespace a
        LEFT JOIN platform_tenant t ON t.id=a.tenant_id
        LEFT JOIN k8s_cluster c ON c.cluster_id=a.cluster_id
        WHERE a.lifecycle IN ('EXPIRED','STOPPING','STOPPED','DELETING','RESTORING','ALLOCATION_FAILED','ALLOCATING')
           OR (a.lifecycle='ACTIVE' AND a.expires_at <= UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0)
        ORDER BY CASE WHEN a.lifecycle='EXPIRED' THEN 0 ELSE 1 END, a.expires_at, a.id
        """)
    List<RecoveryRow> recoveryQueue();

    record ClusterChoice(String clusterId, String clusterName) {}

    @Select("SELECT cluster_id, cluster_name FROM k8s_cluster WHERE deleted_at IS NULL AND enabled=1 ORDER BY cluster_name, cluster_id")
    List<ClusterChoice> clusterChoices();
    @Select("""
        <script>SELECT * FROM platform_tenant_namespace WHERE lifecycle='ACTIVE'
        AND expires_at BETWEEN UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0 AND UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000.0+604800000
        <if test="tenant != null">AND tenant_id=#{tenant}</if> ORDER BY expires_at</script>
        """)
    List<com.coding.data.models.auth.PlatformTenantNamespace> soon(@Param("tenant") String tenant);

    @Insert("INSERT IGNORE INTO platform_namespace_reminder(allocation_id,expires_at,days_left,recipient) VALUES(#{allocation},#{until},#{days},#{user})")
    int deliver(@Param("allocation") String allocation, @Param("until") long until, @Param("days") int days, @Param("user") String user);
    @Select("SELECT cluster_id FROM k8s_cluster WHERE cluster_id=#{id} AND enabled=1 AND deleted_at IS NULL FOR UPDATE")
    String lockEnabledCluster(String id);

    @Select("SELECT id FROM platform_namespace_request WHERE cluster_id=#{clusterId} AND namespace=#{namespace} AND kind='OPEN' AND status IN ('PENDING','PROVISIONING','EXEC_FAILED') LIMIT 1 FOR UPDATE")
    String openInProgress(@Param("clusterId") String clusterId, @Param("namespace") String namespace);

    @Insert("""
        INSERT INTO platform_namespace_request(id, tenant_id, applicant, kind, allocation_id, namespace, cluster_id,
          purpose, expires_at, quota_key, baseline, target_value, quota_items_json, gpu_items_json, source_request_id, previous_expires_at)
        VALUES(#{id}, #{tenantId}, #{applicant}, #{kind}, #{allocationId}, #{namespace}, #{clusterId},
          #{purpose}, #{expiresAt}, #{quotaKey}, #{baseline}, #{targetValue}, #{quotaItemsJson}, #{gpuItemsJson}, #{sourceRequestId}, #{previousExpiresAt})
        """)
    int insert(NamespaceRequest row);

    @Select("SELECT r.*, c.cluster_name FROM platform_namespace_request r LEFT JOIN k8s_cluster c ON c.cluster_id=r.cluster_id WHERE r.tenant_id=#{tenantId} AND applicant=#{actor} ORDER BY r.created_at DESC,r.id DESC")
    List<NamespaceRequest> mine(@Param("tenantId") String tenantId, @Param("actor") String actor);

    @Select("SELECT r.*, c.cluster_name FROM platform_namespace_request r LEFT JOIN k8s_cluster c ON c.cluster_id=r.cluster_id WHERE r.tenant_id=#{tenantId} ORDER BY r.created_at DESC,r.id DESC")
    List<NamespaceRequest> list(String tenantId);

    @Select("""
        <script>
        SELECT r.*, t.name AS tenant_name, c.cluster_name FROM platform_namespace_request r
        LEFT JOIN k8s_cluster c ON c.cluster_id=r.cluster_id LEFT JOIN platform_tenant t ON t.id = r.tenant_id
        <if test="pendingOnly">WHERE r.status IN ('PENDING','PROVISIONING','EXEC_FAILED')</if>
        ORDER BY r.created_at DESC, r.id DESC
        </script>
        """)
    List<NamespaceRequest> reviewQueue(@Param("pendingOnly") boolean pendingOnly);

    @Select("SELECT id FROM platform_namespace_request WHERE id=#{id}")
    String submitted(String id);

    @Select("SELECT * FROM platform_namespace_request WHERE id=#{id}")
    NamespaceRequest findForComparison(String id);

    @Select("SELECT * FROM platform_namespace_request WHERE id=#{id} FOR UPDATE")
    NamespaceRequest lock(String id);

    @Update("""
        UPDATE platform_namespace_request SET status=#{status},reason=#{reason},reviewer=#{reviewer},
          reviewed_at=#{reviewedAt}, execution_error=#{executionError}, executor=#{executor}, execution_attempt=#{executionAttempt}, cluster_id=#{clusterId},allocation_id=#{allocationId},approved_value=#{approvedValue},quota_items_json=#{quotaItemsJson},gpu_items_json=#{gpuItemsJson},gpu_namespace_uid=#{gpuNamespaceUid} WHERE id=#{id}
        """)
    int reviewed(NamespaceRequest row);
}

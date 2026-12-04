package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppCopy;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.springframework.stereotype.Repository;

@Repository
public interface PlatformAppCopyMapper {
    String COLUMNS = "target_app_id, source_app_id, source_release_no, request_id, pending_json";

    @Select("SELECT " + COLUMNS + " FROM platform_app_copy WHERE target_app_id=#{targetAppId}")
    PlatformAppCopy selectByTarget(@Param("targetAppId") String targetAppId);

    @Select("SELECT " + COLUMNS + " FROM platform_app_copy WHERE target_app_id=#{targetAppId} FOR UPDATE")
    PlatformAppCopy selectByTargetForUpdate(@Param("targetAppId") String targetAppId);

    @Update("UPDATE platform_app_copy SET pending_json=#{pendingJson} WHERE target_app_id=#{targetAppId}")
    int updatePending(@Param("targetAppId") String targetAppId, @Param("pendingJson") String pendingJson);

    @Select("SELECT " + COLUMNS + " FROM platform_app_copy WHERE source_app_id=#{sourceAppId} AND request_id=#{requestId}")
    PlatformAppCopy selectByRequest(@Param("sourceAppId") String sourceAppId, @Param("requestId") String requestId);

    /** 只锁目标命名空间分配。其他命名空间的复制可并行。 */
    @Select("""
            SELECT n.id FROM platform_tenant_namespace n
            WHERE n.tenant_id=#{tenantId} AND n.cluster_id=#{clusterId} AND n.namespace=#{namespace}
              AND n.lifecycle='ACTIVE' AND (n.expires_at IS NULL OR n.expires_at > UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000)
              AND EXISTS (SELECT 1 FROM platform_tenant t WHERE t.id=n.tenant_id AND t.status=1 AND t.deleted_at IS NULL)
              AND EXISTS (SELECT 1 FROM k8s_cluster c WHERE c.cluster_id=n.cluster_id AND c.enabled=1 AND c.deleted_at IS NULL)
            FOR UPDATE
            """)
    String lockTargetAllocation(@Param("tenantId") String tenantId, @Param("clusterId") String clusterId,
                                @Param("namespace") String namespace);

    @Insert("INSERT INTO platform_app_copy (" + COLUMNS + ") VALUES "
            + "(#{targetAppId},#{sourceAppId},#{sourceReleaseNo},#{requestId},#{pendingJson})")
    int insert(PlatformAppCopy row);
}

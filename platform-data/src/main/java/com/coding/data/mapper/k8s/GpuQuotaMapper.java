package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.GpuPodClaim;
import com.coding.data.models.k8s.GpuQuotaScope;
import java.sql.Timestamp;
import java.util.List;
import org.apache.ibatis.annotations.*;
import org.springframework.stereotype.Repository;

@Repository
public interface GpuQuotaMapper {
    @Select("SELECT cluster_id,namespace_name,namespace_uid FROM platform_gpu_quota_scope ORDER BY cluster_id,namespace_name")
    List<GpuQuotaScope> scopes();

    @Insert("""
        INSERT INTO platform_gpu_quota_scope(cluster_id,namespace_name,namespace_uid,rules_json)
        VALUES(#{cluster},#{ns},#{uid},'[]') ON DUPLICATE KEY UPDATE namespace_name=VALUES(namespace_name)
        """)
    void ensure(@Param("cluster") String cluster,@Param("ns") String namespace,@Param("uid") String uid);

    @Select("SELECT * FROM platform_gpu_quota_scope WHERE cluster_id=#{cluster} AND namespace_name=#{ns} FOR UPDATE")
    GpuQuotaScope lock(@Param("cluster") String cluster,@Param("ns") String namespace);

    @Update("UPDATE platform_gpu_quota_scope SET rules_json=#{rulesJson},namespace_uid=#{namespaceUid} WHERE cluster_id=#{clusterId} AND namespace_name=#{namespaceName}")
    void save(GpuQuotaScope scope);

    @Delete("DELETE FROM platform_gpu_quota_scope WHERE cluster_id=#{clusterId} AND namespace_name=#{namespaceName} AND namespace_uid=#{namespaceUid}")
    void remove(GpuQuotaScope scope);

    @Select("SELECT * FROM platform_gpu_pod_claim WHERE cluster_id=#{clusterId} AND namespace_name=#{namespaceName} FOR UPDATE")
    List<GpuPodClaim> claims(GpuQuotaScope scope);

    @Select("SELECT CURRENT_TIMESTAMP(3)")
    Timestamp databaseTime();

    @Insert("""
        INSERT INTO platform_gpu_pod_claim(cluster_id,namespace_name,pod_uid,request_uid,pod_name,amounts_json,observed)
        VALUES(#{clusterId},#{namespaceName},#{podUid},#{requestUid},#{podName},#{amountsJson},#{observed})
        """)
    void insert(GpuPodClaim claim);

    @Update("UPDATE platform_gpu_pod_claim SET observed=true WHERE cluster_id=#{clusterId} AND namespace_name=#{namespaceName} AND pod_uid=#{podUid}")
    void observe(GpuPodClaim claim);

    @Delete("DELETE FROM platform_gpu_pod_claim WHERE cluster_id=#{clusterId} AND namespace_name=#{namespaceName} AND pod_uid=#{podUid}")
    void removeClaim(GpuPodClaim claim);
}

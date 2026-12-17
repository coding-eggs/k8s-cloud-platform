package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.GpuQuotaPolicy;
import java.util.List;
import org.apache.ibatis.annotations.*;
import org.springframework.stereotype.Repository;

/** Persist the desired policy before applying dependent Kubernetes objects; fence acknowledgement by UID and revision. */
@Repository
public interface GpuQuotaPolicyMapper {
    @Insert("""
        INSERT INTO platform_gpu_quota_policy(cluster_id,namespace_name,namespace_uid,revision,desired_json,status)
        VALUES(#{cluster},#{ns},#{uid},0,'[]','NEW') ON DUPLICATE KEY UPDATE namespace_name=VALUES(namespace_name)
        """)
    void ensure(@Param("cluster") String cluster,@Param("ns") String ns,@Param("uid") String uid);

    @Select("SELECT * FROM platform_gpu_quota_policy WHERE cluster_id=#{cluster} AND namespace_name=#{ns} FOR UPDATE")
    GpuQuotaPolicy lock(@Param("cluster") String cluster,@Param("ns") String ns);

    @Select("SELECT * FROM platform_gpu_quota_policy WHERE cluster_id=#{cluster} AND namespace_name=#{ns}")
    GpuQuotaPolicy find(@Param("cluster") String cluster,@Param("ns") String ns);

    @Update("""
        UPDATE platform_gpu_quota_policy SET namespace_uid=#{newUid},revision=0,desired_json='[]',status='NEW',message=NULL
        WHERE cluster_id=#{cluster} AND namespace_name=#{ns} AND namespace_uid=#{oldUid}
        """)
    int reset(@Param("cluster") String cluster,@Param("ns") String ns,
              @Param("oldUid") String oldUid,@Param("newUid") String newUid);

    @Update("""
        UPDATE platform_gpu_quota_policy SET revision=revision+1,desired_json=#{desiredJson},status='PENDING',message=NULL
        WHERE cluster_id=#{cluster} AND namespace_name=#{ns} AND namespace_uid=#{uid} AND revision=#{expectedRevision}
        """)
    int start(@Param("cluster") String cluster,@Param("ns") String ns,@Param("uid") String uid,
              @Param("expectedRevision") long expectedRevision,@Param("desiredJson") String desiredJson);

    @Update("""
        UPDATE platform_gpu_quota_policy SET status=#{status},message=#{message}
        WHERE cluster_id=#{cluster} AND namespace_name=#{ns} AND namespace_uid=#{uid} AND revision=#{revision}
        """)
    int finish(@Param("cluster") String cluster,@Param("ns") String ns,@Param("uid") String uid,
               @Param("revision") long revision,@Param("status") String status,@Param("message") String message);

    @Delete("DELETE FROM platform_gpu_quota_policy WHERE cluster_id=#{cluster} AND namespace_name=#{ns} AND namespace_uid=#{uid} AND revision=#{revision}")
    int retire(@Param("cluster") String cluster,@Param("ns") String ns,@Param("uid") String uid,@Param("revision") long revision);

    @Select("SELECT * FROM platform_gpu_quota_policy WHERE revision>0 ORDER BY cluster_id,namespace_name")
    List<GpuQuotaPolicy> managed();

    @Select("SELECT * FROM platform_gpu_quota_policy WHERE cluster_id=#{cluster} AND revision>0 ORDER BY namespace_name")
    List<GpuQuotaPolicy> forCluster(@Param("cluster") String cluster);
}

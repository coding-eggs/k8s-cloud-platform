package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.GpuValidationRun;
import org.apache.ibatis.annotations.*;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface GpuValidationMapper {
    String COLUMNS = "id,cluster_id,group_key,attempt,status,created_at,finished_at,representative,job_uid,"
            + "request_json,group_json,evidence_json,message,cleanup_pending,recovery_message,race_retries";

    @Select("SELECT cluster_id FROM k8s_cluster WHERE enabled=true AND deleted_at IS NULL ORDER BY cluster_id")
    List<String> enabledClusters();

    // Held only around short SQL decisions (manual retest, attempt numbering and cluster concurrency).
    @Select("SELECT cluster_id FROM k8s_cluster WHERE cluster_id=#{cluster} AND enabled=true AND deleted_at IS NULL FOR UPDATE")
    String lockCluster(String cluster);

    @Select("SELECT "+COLUMNS+" FROM platform_gpu_validation_run WHERE cluster_id=#{cluster} AND group_key=#{groupKey} ORDER BY attempt DESC LIMIT 1")
    GpuValidationRun latest(@Param("cluster") String cluster,@Param("groupKey") String groupKey);

    @Select("SELECT "+COLUMNS+" FROM platform_gpu_validation_run r WHERE cluster_id=#{cluster} AND NOT EXISTS "
            +"(SELECT 1 FROM platform_gpu_validation_run n WHERE n.cluster_id=r.cluster_id AND n.group_key=r.group_key AND n.attempt>r.attempt)")
    List<GpuValidationRun> latestForCluster(String cluster);

    @Select("SELECT "+COLUMNS+" FROM platform_gpu_validation_run WHERE cluster_id=#{cluster} AND (status='RUNNING' OR cleanup_pending=true) ORDER BY created_at,id")
    List<GpuValidationRun> work(String cluster);

    @Select("SELECT "+COLUMNS+" FROM platform_gpu_validation_run WHERE cluster_id=#{cluster} AND group_key=#{key} ORDER BY attempt DESC")
    List<GpuValidationRun> history(@Param("cluster") String cluster, @Param("key") String key);

    @Select("SELECT log_text FROM platform_gpu_validation_run WHERE id=#{id} AND cluster_id=#{cluster}")
    String archivedLog(@Param("cluster") String cluster,@Param("id") String id);

    @Select("SELECT "+COLUMNS+" FROM platform_gpu_validation_run WHERE id=#{id} FOR UPDATE")
    GpuValidationRun lock(String id);

    @Insert("""
        INSERT INTO platform_gpu_validation_run (id,cluster_id,group_key,attempt,status,created_at,group_json,message,race_retries)
        VALUES (#{id},#{clusterId},#{groupKey},#{attempt},#{status},#{createdAt},#{groupJson},#{message},#{raceRetries})
        """)
    void insert(GpuValidationRun run);

    @Update("""
        UPDATE platform_gpu_validation_run SET status=#{status},finished_at=#{finishedAt},representative=#{representative},
        job_uid=#{jobUid},request_json=#{requestJson},group_json=#{groupJson},evidence_json=#{evidenceJson},message=#{message},
        cleanup_pending=#{cleanupPending}, recovery_message=#{recoveryMessage}, log_text=COALESCE(#{logText},log_text) WHERE id=#{id}
        """)
    void save(GpuValidationRun run);
}

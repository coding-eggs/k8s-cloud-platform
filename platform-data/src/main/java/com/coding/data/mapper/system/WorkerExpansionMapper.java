package com.coding.data.mapper.system;

import com.coding.data.models.system.WorkerRegistration;
import org.apache.ibatis.annotations.*;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface WorkerExpansionMapper {
    String PROJECTION = """
        SELECT e.job_id,e.cluster_id,e.cluster_uid,e.started_at,e.deadline,e.checked_at,e.error,
               r.name,r.ip,r.ssh_user,r.ssh_port,r.phase,r.node_uid
        FROM platform_worker_expansion e JOIN platform_worker_registration r ON e.job_id=r.job_id
        """;

    @Insert("""
        INSERT INTO platform_worker_expansion(job_id,cluster_id,cluster_uid,baseline_uids,started_at,deadline,checked_at)
        VALUES(#{jobId},#{clusterId},#{clusterUid},#{baselineUids},#{startedAt},#{deadline},#{startedAt})
        """)
    void addJob(WorkerRegistration job);

    @Insert("""
        INSERT INTO platform_worker_registration(job_id,cluster_uid,name,ip,ssh_user,ssh_port,phase)
        VALUES(#{jobId},#{clusterUid},#{name},#{ip},#{sshUser},#{sshPort},'WAITING')
        """)
    void addHost(WorkerRegistration worker);

    @Select(PROJECTION + " WHERE e.cluster_id=#{clusterId} ORDER BY e.started_at DESC,r.name")
    List<WorkerRegistration> history(String clusterId);

    @Select(PROJECTION + " WHERE e.job_id=#{jobId} ORDER BY r.name")
    List<WorkerRegistration> workers(String jobId);

    @Select("SELECT * FROM platform_worker_expansion WHERE job_id=#{jobId} FOR UPDATE")
    WorkerRegistration lockJob(String jobId);

    @Select("""
        SELECT DISTINCT e.job_id FROM platform_worker_expansion e JOIN platform_worker_registration r ON r.job_id=e.job_id
        WHERE r.phase IN ('WAITING','REGISTERED') AND e.checked_at < #{before} ORDER BY e.job_id
        """)
    List<String> due(long before);

    @Update("UPDATE platform_worker_registration SET phase=#{phase},node_uid=#{nodeUid} WHERE job_id=#{jobId} AND name=#{name}")
    void updateHost(WorkerRegistration worker);

    @Update("UPDATE platform_worker_expansion SET error=#{error},checked_at=#{checkedAt},deadline=#{deadline} WHERE job_id=#{jobId}")
    void checked(WorkerRegistration job);
}

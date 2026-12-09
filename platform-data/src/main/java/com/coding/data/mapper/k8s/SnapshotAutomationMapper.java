package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import org.apache.ibatis.annotations.*;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface SnapshotAutomationMapper {
    @Insert("""
        INSERT INTO platform_snapshot_plan (id,allocation_id,owner_name,pvc_name,pvc_uid,class_name,
            local_time,zone_id,retain_count,channel,next_at,tenant_id,cluster_id,namespace,platform_scope) VALUES
            (#{id},#{allocationId},#{ownerName},#{pvcName},#{pvcUid},#{className},
             #{localTime},#{zoneId},#{retainCount},#{channel},#{nextAt},#{tenantId},#{clusterId},#{namespace},#{platformScope})
        """)
    void insertPlan(SnapshotPlan plan);

    @Select("SELECT * FROM platform_snapshot_plan WHERE allocation_id=#{allocation} ORDER BY next_at,id")
    List<SnapshotPlan> plans(String allocation);

    @Select("SELECT id FROM platform_snapshot_plan WHERE paused=false AND next_at<=#{now} ORDER BY next_at")
    List<String> due(long now);

    @Select("SELECT * FROM platform_snapshot_plan WHERE id=#{id} FOR UPDATE")
    SnapshotPlan lockPlan(String id);

    @Update("UPDATE platform_snapshot_plan SET next_at=#{nextAt},paused=#{paused},skip_before=#{skipBefore} WHERE id=#{id}")
    void schedule(SnapshotPlan plan);

    @Insert("""
        INSERT INTO platform_snapshot_run (id,allocation_id,owner_name,kind,state,plan_id,snapshot_name,
            snapshot_uid,owner_token,storage_class_name,access_mode,size,due_at,started_at,platform_scope) VALUES
            (#{id},#{allocationId},#{ownerName},#{kind},#{state},#{planId},#{snapshotName},
             #{snapshotUid},#{ownerToken},#{storageClassName},#{accessMode},#{size},#{dueAt},#{startedAt},#{platformScope})
        """)
    void insertRun(SnapshotRun run);

    @Select("SELECT * FROM platform_snapshot_run WHERE allocation_id=#{allocation} ORDER BY started_at DESC,id LIMIT 200")
    List<SnapshotRun> history(String allocation);

    @Select("SELECT id FROM platform_snapshot_run WHERE state='PENDING' OR cleanup_pending=true ORDER BY started_at")
    List<String> work();

    @Select("SELECT * FROM platform_snapshot_run WHERE id=#{id} FOR UPDATE")
    SnapshotRun lockRun(String id);

    @Update("""
        UPDATE platform_snapshot_run SET state=#{state},snapshot_uid=#{snapshotUid},pvc_uid=#{pvcUid},
            pod_uid=#{podUid},namespace_uid=#{namespaceUid},finished_at=#{finishedAt},message=#{message},cleanup_pending=#{cleanupPending},
            snapshot_cursor=#{snapshotCursor},pvc_cursor=#{pvcCursor},pod_cursor=#{podCursor},
            notice_state=#{noticeState} WHERE id=#{id}
        """)
    void progress(SnapshotRun run);

    @Select("""
        SELECT * FROM platform_snapshot_run WHERE plan_id=#{planId} AND kind='SNAPSHOT'
          AND state='SUCCEEDED' AND retired=false ORDER BY due_at DESC
        """)
    List<SnapshotRun> retained(String planId);

    @Select("""
        SELECT count(*) FROM platform_snapshot_run WHERE allocation_id=#{allocationId}
        AND kind='VERIFY' AND snapshot_uid=#{snapshotUid} AND (state='PENDING' OR cleanup_pending=true)
        """)
    int verifying(SnapshotRun snapshot);

    @Update("UPDATE platform_snapshot_run SET retired=true WHERE id=#{id}")
    void retire(String id);

    @Select("SELECT id FROM platform_snapshot_run WHERE notice_state='PENDING'")
    List<String> notices();

    @Update("UPDATE platform_snapshot_run SET notice_state='SENDING' WHERE id=#{id} AND notice_state='PENDING'")
    int claimNotice(String id);

    @Update("UPDATE platform_snapshot_run SET notice_state=#{state},notice_error=#{error} WHERE id=#{id}")
    void noticeResult(@Param("id") String id,@Param("state") String state,@Param("error") String error);
}

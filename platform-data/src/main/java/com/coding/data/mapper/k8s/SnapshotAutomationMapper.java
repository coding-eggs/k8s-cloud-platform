package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface SnapshotAutomationMapper {
    void insertPlan(SnapshotPlan plan);

    List<SnapshotPlan> plans(String allocation);

    List<String> due(long now);

    SnapshotPlan lockPlan(String id);

    void schedule(SnapshotPlan plan);

    void insertRun(SnapshotRun run);

    List<SnapshotRun> history(String allocation);

    List<String> work();

    SnapshotRun lockRun(String id);

    void progress(SnapshotRun run);

    List<SnapshotRun> retained(String planId);

    int verifying(SnapshotRun snapshot);

    void retire(String id);

    List<String> notices();

    int claimNotice(String id);

    void noticeResult(@Param("id") String id,@Param("state") String state,@Param("error") String error);
}

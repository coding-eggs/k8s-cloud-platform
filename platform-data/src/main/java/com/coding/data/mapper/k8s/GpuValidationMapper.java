package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.GpuValidationRun;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface GpuValidationMapper {
    List<String> enabledClusters();

    // Held only around short SQL decisions (manual retest, attempt numbering and cluster concurrency).
    String lockCluster(String cluster);

    GpuValidationRun latest(@Param("cluster") String cluster,@Param("groupKey") String groupKey);

    List<GpuValidationRun> latestForCluster(String cluster);

    List<GpuValidationRun> work(String cluster);

    List<GpuValidationRun> history(@Param("cluster") String cluster, @Param("key") String key);

    String archivedLog(@Param("cluster") String cluster,@Param("id") String id);

    GpuValidationRun lock(String id);

    void insert(GpuValidationRun run);

    void save(GpuValidationRun run);
}

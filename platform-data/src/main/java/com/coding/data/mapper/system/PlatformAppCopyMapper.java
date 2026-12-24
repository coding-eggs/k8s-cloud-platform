package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppCopy;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface PlatformAppCopyMapper {
    PlatformAppCopy selectByTarget(@Param("targetAppId") String targetAppId);

    PlatformAppCopy selectByTargetForUpdate(@Param("targetAppId") String targetAppId);

    int updatePending(@Param("targetAppId") String targetAppId, @Param("pendingJson") String pendingJson);

    PlatformAppCopy selectByRequest(@Param("sourceAppId") String sourceAppId, @Param("requestId") String requestId);

    /** 只锁目标命名空间分配。其他命名空间的复制可并行。 */
    String lockTargetAllocation(@Param("tenantId") String tenantId, @Param("clusterId") String clusterId,
                                @Param("namespace") String namespace);

    int insert(PlatformAppCopy row);
}

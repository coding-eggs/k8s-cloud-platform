package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformObjectQuota;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

/** 对象存储按租户的桶配额（表 platform_object_quota）。没有记录 = 平台默认值。 */
@Repository
public interface PlatformObjectQuotaMapper {

    /**
     * 按集群与租户查询对象存储配额。
     *
     * @param clusterId 集群 ID
     * @param tenantId 租户 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformObjectQuota selectByClusterTenant(@Param("clusterId") String clusterId,
                                              @Param("tenantId") String tenantId);

    /**
     * 新增对象存储配额，遇到重复键时更新已有记录。
     *
     * @param record 对象存储配额记录
     * @return 受影响的行数
     */
    int upsert(PlatformObjectQuota record);
}

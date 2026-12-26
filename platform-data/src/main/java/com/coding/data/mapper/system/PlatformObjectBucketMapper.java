package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformObjectBucket;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 对象存储桶台账（表 platform_object_bucket）。 */
@Repository
public interface PlatformObjectBucketMapper {

    /**
     * 写入一条存储桶。
     *
     * @param record 存储桶记录
     * @return 受影响的行数
     */
    int insert(PlatformObjectBucket record);

    /**
     * 按 ID 查询存储桶。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformObjectBucket selectById(@Param("id") String id);

    /**
     * 查询管理员视图下指定集群的全部未删除存储桶。
     *
     * @param clusterId 集群 ID
     * @return 按创建时间倒序排列的存储桶台账记录
     */
    List<PlatformObjectBucket> selectByCluster(@Param("clusterId") String clusterId);

    /**
     * 查询租户在指定集群的未删除存储桶。
     *
     * @param clusterId 集群 ID
     * @param tenantId 存储桶所属租户 ID
     * @return 按创建时间倒序排列的存储桶台账记录
     */
    List<PlatformObjectBucket> selectByTenant(@Param("clusterId") String clusterId,
                                              @Param("tenantId") String tenantId);

    /**
     * 在指定集群中按桶名查找有效存储桶。
     *
     * @param clusterId 集群 ID
     * @param bucket 存储桶名称
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformObjectBucket selectActiveByBucket(@Param("clusterId") String clusterId,
                                              @Param("bucket") String bucket);

    /**
     * 统计租户在指定集群的有效存储桶。
     *
     * @param clusterId 集群 ID
     * @param tenantId 租户 ID
     * @return 有效存储桶数量
     */
    int countActiveByTenant(@Param("clusterId") String clusterId,
                            @Param("tenantId") String tenantId);

    /**
     * 标记存储桶已删除。
     *
     * @param id 记录 ID
     * @param deletedAt 删除时间
     * @return 受影响的行数
     */
    int softDelete(@Param("id") String id, @Param("deletedAt") Date deletedAt);

    /**
     * 更新未删除存储桶的容量上限。调用方先在 S3 侧设置配额，此处仅更新台账。
     *
     * @param id 存储桶记录 ID
     * @param quotaBytes 容量上限，单位为字节，{@code null} 表示不限
     * @param updatedAt 台账更新时间
     * @return 受影响的存储桶行数
     */
    int updateQuota(@Param("id") String id, @Param("quotaBytes") Long quotaBytes,
                    @Param("updatedAt") Date updatedAt);

    /**
     * 更新未删除存储桶的匿名读标记。调用方先在 S3 侧设置权限，此处仅更新台账。
     *
     * @param id 存储桶记录 ID
     * @param anonymousRead 是否允许匿名读取
     * @param updatedAt 台账更新时间
     * @return 受影响的存储桶行数
     */
    int updateAnonymousRead(@Param("id") String id, @Param("anonymousRead") boolean anonymousRead,
                            @Param("updatedAt") Date updatedAt);
}

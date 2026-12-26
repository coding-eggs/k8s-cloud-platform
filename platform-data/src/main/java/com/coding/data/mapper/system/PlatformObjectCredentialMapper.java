package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformObjectCredential;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 对象存储凭据台账（表 platform_object_credential）。密钥本体在 K8s Secret，不在这张表。 */
@Repository
public interface PlatformObjectCredentialMapper {

    /**
     * 写入一条对象存储凭据。
     *
     * @param record 对象存储凭据记录
     * @return 受影响的行数
     */
    int insert(PlatformObjectCredential record);

    /**
     * 按 ID 查询对象存储凭据。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformObjectCredential selectById(@Param("id") String id);

    /**
     * 查询指定存储桶仍然生效的凭据。
     *
     * @param bucketId 存储桶记录 ID
     * @return 按创建时间倒序排列的 ACTIVE 凭据台账记录
     */
    List<PlatformObjectCredential> selectActiveByBucket(@Param("bucketId") String bucketId);

    /**
     * 汇总租户在指定集群各存储桶下仍然生效的凭据。
     *
     * @param clusterId 集群 ID
     * @param tenantId 凭据所属租户 ID
     * @return 按创建时间倒序排列的 ACTIVE 凭据台账记录
     */
    List<PlatformObjectCredential> selectActiveByTenant(@Param("clusterId") String clusterId,
                                                        @Param("tenantId") String tenantId);

    /**
     * 记录对象存储凭据的吊销时间。
     *
     * @param id 记录 ID
     * @param revokedAt 吊销时间
     * @return 受影响的行数
     */
    int revoke(@Param("id") String id, @Param("revokedAt") Date revokedAt);
}

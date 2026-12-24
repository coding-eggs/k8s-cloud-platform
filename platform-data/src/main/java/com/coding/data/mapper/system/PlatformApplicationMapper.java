package com.coding.data.mapper.system;

import java.util.Collection;
import com.coding.data.models.system.StatusCount;
import com.coding.data.models.system.PlatformApplication;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 应用台账（表 platform_application）。 */
@Repository
public interface PlatformApplicationMapper {
    /**
     * 核对应用所记录的命名空间归属是否与分配记录冲突。
     *
     * @param app 应用记录
     * @return 是否存在归属冲突
     */
    boolean ownershipConflict(PlatformApplication app);

    /**
     * 写入一条应用。
     *
     * @param record 应用记录
     * @return 受影响的行数
     */
    int insert(PlatformApplication record);

    /**
     * 按 ID 更新应用。
     *
     * @param record 应用记录
     * @return 受影响的行数
     */
    int updateById(PlatformApplication record);

    /** 应用设置的乐观锁写：version 不匹配返回 0；settingsJson 为 null = 清空 */
    int updateSettings(@Param("id") String id, @Param("settingsJson") String settingsJson,
                       @Param("version") Integer version, @Param("updatedAt") Date updatedAt);

    /**
     * 按 ID 查询应用。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformApplication selectById(@Param("id") String id);

    /**
     * 在指定租户的可访问范围内按 ID 查询应用。
     *
     * @param id 记录 ID
     * @param tenantId 租户 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformApplication selectAccessibleById(@Param("id") String id, @Param("tenantId") String tenantId);

    /**
     * 按 ID 查询并锁定应用。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformApplication selectByIdForUpdate(@Param("id") String id);

    /** clusterId 为空 = 该租户在所有集群的应用 */
    List<PlatformApplication> selectByTenant(@Param("tenantId") String tenantId,
                                             @Param("clusterId") String clusterId);

    /**
     * 按租户、集群、命名空间和搜索词筛选应用。
     *
     * @param tenantId 租户 ID
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @param term 搜索词
     * @return 符合条件的记录列表
     */
    List<PlatformApplication> searchActive(@Param("tenantId") String tenantId, @Param("clusterId") String clusterId,
                                           @Param("namespace") String namespace, @Param("term") String term);

    /**
     * 标记应用已删除。
     *
     * @param id 记录 ID
     * @param deletedAt 删除时间
     * @return 受影响的行数
     */
    int softDelete(@Param("id") String id, @Param("deletedAt") Date deletedAt);

    /** 概览计数；clusterId 为 null = 全部集群，namespaces 为 null = 不限、空集合 = 无结果 */
    List<StatusCount> countByStatus(@Param("clusterId") String clusterId,
                                    @Param("namespaces") Collection<String> namespaces);
}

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

    /**
     * 按设置版本号进行乐观锁更新。
     *
     * @param id 应用 ID
     * @param settingsJson 应用设置 JSON，传 {@code null} 时清空设置
     * @param version 期望匹配的当前设置版本号
     * @param updatedAt 设置更新时间
     * @return 更新并递增设置版本号的记录数
     */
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

    /**
     * 按租户可见范围和集群筛选应用。
     *
     * @param tenantId 租户 ID，传 {@code null} 时不按租户及其有效分配过滤
     * @param clusterId 集群 ID，传 {@code null} 或空串时不限集群
     * @return 按创建时间倒序排列的未删除应用列表
     */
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

    /**
     * 为概览统计不同状态的应用数量。
     *
     * @param clusterId 集群 ID，传 {@code null} 时不限集群
     * @param namespaces 命名空间范围，传 {@code null} 时不限，空集合不匹配任何应用
     * @return 未删除应用按状态分组的计数
     */
    List<StatusCount> countByStatus(@Param("clusterId") String clusterId,
                                    @Param("namespaces") Collection<String> namespaces);
}

package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformMiddlewareInstance;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 中间件实例台账（表 platform_middleware_instance）。 */
@Repository
public interface PlatformMiddlewareInstanceMapper {

    /**
     * 写入一条中间件实例。
     *
     * @param record 中间件实例记录
     * @return 受影响的行数
     */
    int insert(PlatformMiddlewareInstance record);

    /**
     * 按 ID 更新中间件实例。
     *
     * @param record 中间件实例记录
     * @return 受影响的行数
     */
    int updateById(PlatformMiddlewareInstance record);

    /**
     * 按主键查询中间件实例。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformMiddlewareInstance selectByPrimaryKey(@Param("id") String id);

    /**
     * 在指定租户的可访问范围内按 ID 查询中间件实例。
     *
     * @param id 记录 ID
     * @param tenantId 租户 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformMiddlewareInstance selectAccessibleById(@Param("id") String id, @Param("tenantId") String tenantId);

    /**
     * 按应用和画布节点查询最近创建的未删除实例，排除重试前已软删除的失败记录。
     *
     * @param appId 应用 ID
     * @param appNodeId 应用画布中的节点 ID
     * @return 最新的实例记录，未找到时为 {@code null}
     */
    PlatformMiddlewareInstance selectLatestByAppNode(@Param("appId") String appId,
                                                     @Param("appNodeId") String appNodeId);

    /**
     * 查询指定集群的中间件实例。
     *
     * @param clusterId 集群 ID
     * @param code 中间件编码，为 {@code null} 或空串时不限类型
     * @return 符合条件的记录列表
     */
    List<PlatformMiddlewareInstance> selectByCluster(@Param("clusterId") String clusterId,
                                                     @Param("code") String code);

    /**
     * 跨集群查询租户的未删除实例，只保留原命名空间分配仍然有效的记录。
     *
     * @param tenantId 实例所属租户 ID
     * @param code 中间件编码，为 {@code null} 或空串时不限类型
     * @return 按创建时间倒序排列的可见实例
     */
    List<PlatformMiddlewareInstance> selectByTenant(@Param("tenantId") String tenantId,
                                                    @Param("code") String code);

    /**
     * 平台视图下跨租户、跨集群查询中间件实例。
     *
     * @param code 中间件编码，为 {@code null} 或空串时不限类型
     * @return 按创建时间倒序排列的未删除实例
     */
    List<PlatformMiddlewareInstance> selectAll(@Param("code") String code);

    /**
     * 清空单个实例的应用和画布节点关联，转交中间件模块管理。{@code updateById} 无法将这两列置空。
     *
     * @param id 中间件实例 ID
     * @return 受影响的实例行数
     */
    int clearApp(@Param("id") String id);

    /**
     * 删除应用时批量清空实例的应用和画布节点关联，包括没有依赖记录的旧实例。
     *
     * @param appId 待删除的应用 ID
     * @return 受影响的实例行数
     */
    int clearByApp(@Param("appId") String appId);

    /**
     * 标记中间件实例已删除。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int softDelete(@Param("id") String id);
}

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

    /** code 为空 = 该集群全部 */
    /** 应用画布建的实例：按「应用 + 节点」找最近一条（重试时旧失败行已软删） */
    PlatformMiddlewareInstance selectLatestByAppNode(@Param("appId") String appId,
                                                     @Param("appNodeId") String appNodeId);

    /**
     * 查询指定集群的中间件实例。
     *
     * @param clusterId 集群 ID
     * @param code 编码
     * @return 符合条件的记录列表
     */
    List<PlatformMiddlewareInstance> selectByCluster(@Param("clusterId") String clusterId,
                                                     @Param("code") String code);

    /** 租户级列表：跨集群（列表页不挂顶栏）；code 为空 = 该租户全部 */
    List<PlatformMiddlewareInstance> selectByTenant(@Param("tenantId") String tenantId,
                                                    @Param("code") String code);

    /** 平台侧（无租户帽）且未指定集群：全部租户的实例 */
    List<PlatformMiddlewareInstance> selectAll(@Param("code") String code);

    /** 清掉应用来源（app_id / app_node_id）：实例转交中间件模块管理。updateById 不能置空列，所以单独一条。 */
    int clearApp(@Param("id") String id);

    /** 删除应用时一条语句转交它名下全部实例（含没有依赖行的旧实例） */
    int clearByApp(@Param("appId") String appId);

    /**
     * 标记中间件实例已删除。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int softDelete(@Param("id") String id);
}

package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformMiddlewareOperator;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 中间件 Operator 安装状态（表 platform_middleware_operator）。 */
@Repository
public interface PlatformMiddlewareOperatorMapper {

    /**
     * 写入一条中间件操作器。
     *
     * @param record 中间件操作器记录
     * @return 受影响的行数
     */
    int insert(PlatformMiddlewareOperator record);

    /**
     * 按 ID 更新中间件操作器。
     *
     * @param record 中间件操作器记录
     * @return 受影响的行数
     */
    int updateById(PlatformMiddlewareOperator record);

    /**
     * 按主键查询中间件操作器。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformMiddlewareOperator selectByPrimaryKey(@Param("id") String id);

    /**
     * 按集群和中间件编码查询操作器。
     *
     * @param clusterId 集群 ID
     * @param code 编码
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformMiddlewareOperator selectByClusterAndCode(@Param("clusterId") String clusterId,
                                                      @Param("code") String code);

    /**
     * 查询指定集群的中间件操作器。
     *
     * @param clusterId 集群 ID
     * @return 符合条件的记录列表
     */
    List<PlatformMiddlewareOperator> selectByCluster(@Param("clusterId") String clusterId);
}

package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformMiddlewareExpose;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 中间件端点对外暴露（表 platform_middleware_expose）。 */
@Repository
public interface PlatformMiddlewareExposeMapper {

    /**
     * 查询中间件实例的暴露配置。
     *
     * @param instanceId 中间件实例 ID
     * @return 符合条件的记录列表
     */
    List<PlatformMiddlewareExpose> selectByInstance(@Param("instanceId") String instanceId);

    /**
     * 查询指定集群中未删除实例已登记的 NodePort，供分配端口时避让。
     *
     * @param clusterId 集群 ID
     * @return 设置了 NodePort 的端点暴露配置列表
     */
    List<PlatformMiddlewareExpose> selectNodePortsInCluster(@Param("clusterId") String clusterId);

    /**
     * 按实例 ID 和端点键保存暴露配置，已有记录只更新暴露方式、NodePort 和更新时间。
     *
     * @param record 包含实例 ID、端点键及端口配置的暴露记录
     * @return 数据库报告的受影响行数
     */
    int upsert(PlatformMiddlewareExpose record);

    /**
     * 删除指定中间件实例的单个端点配置。
     *
     * @param instanceId 中间件实例 ID
     * @param endpointKey 暴露端点键
     * @return 受影响的行数
     */
    int deleteByKey(@Param("instanceId") String instanceId, @Param("endpointKey") String endpointKey);

    /**
     * 删除指定中间件实例的暴露配置。
     *
     * @param instanceId 中间件实例 ID
     * @return 受影响的行数
     */
    int deleteByInstance(@Param("instanceId") String instanceId);
}

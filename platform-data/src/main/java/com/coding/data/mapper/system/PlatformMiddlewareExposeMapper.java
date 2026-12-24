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

    /** 同集群（未删除实例）里 NodePort 方式的行：给 NodePort 分配避让 */
    List<PlatformMiddlewareExpose> selectNodePortsInCluster(@Param("clusterId") String clusterId);

    /** 按 (instance_id, endpoint_key) 插入或覆盖 mode / node_port */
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

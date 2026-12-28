package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformMiddlewareOperation;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 中间件实例操作记录（表 platform_middleware_operation）。 */
@Repository
public interface PlatformMiddlewareOperationMapper {

    /**
     * 写入一条中间件操作记录。
     *
     * @param record 中间件操作记录
     * @return 受影响的行数
     */
    int insert(PlatformMiddlewareOperation record);

    /**
     * 按 ID 更新仍在等待或执行中的中间件操作，已落定的终态不再覆盖。
     *
     * @param record 中间件操作记录
     * @return 受影响的行数
     */
    int updateById(PlatformMiddlewareOperation record);

    /**
     * 按主键查询中间件操作记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformMiddlewareOperation selectByPrimaryKey(@Param("id") Long id);

    /**
     * 查询中间件实例的操作历史。
     *
     * @param instanceId 中间件实例 ID
     * @return 按操作 ID 倒序排列的操作记录
     */
    List<PlatformMiddlewareOperation> selectByInstance(@Param("instanceId") String instanceId);

    /**
     * 筛选启动后超过指定时长仍处于 PENDING 或 RUNNING 状态的操作，供清理遗留任务。
     *
     * @param minutes 从操作开始时间计算的超时阈值，单位为分钟
     * @return 按操作 ID 升序排列的超时记录，最多 100 条
     */
    List<PlatformMiddlewareOperation> selectStaleRunning(@Param("minutes") int minutes);
}

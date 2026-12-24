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
     * 按 ID 更新中间件操作记录。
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

    /** 某个实例的操作记录（新的在前） */
    List<PlatformMiddlewareOperation> selectByInstance(@Param("instanceId") String instanceId);

    /** 超过 minutes 分钟仍在 PENDING/RUNNING 的操作（进程重启留下的孤儿） */
    List<PlatformMiddlewareOperation> selectStaleRunning(@Param("minutes") int minutes);
}

package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppExecutionLog;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 发布执行的过程日志（表 platform_app_execution_log）。只追加，不改。 */
@Repository
public interface PlatformAppExecutionLogMapper {

    /**
     * 写入一条发布执行日志。
     *
     * @param record 发布执行日志记录
     * @return 受影响的行数
     */
    int insert(PlatformAppExecutionLog record);

    /**
     * 查询指定发布的全部执行日志。
     *
     * @param appId 应用 ID
     * @param releaseNo 应用内的发布号
     * @return 按日志 ID 升序排列的发布日志
     */
    List<PlatformAppExecutionLog> selectByRelease(@Param("appId") String appId, @Param("releaseNo") Integer releaseNo);

    /**
     * 查询最近一条执行日志，供健康检查在追加日志前去重。
     *
     * @param executionId 发布执行 ID
     * @return 该次执行中 ID 最大的日志记录，无日志时为 {@code null}
     */
    PlatformAppExecutionLog selectLastByExecution(@Param("executionId") Long executionId);

    /**
     * 删除应用时清理其全部发布执行日志。
     *
     * @param appId 应用 ID
     * @return 该应用被删除的发布执行日志条数
     */
    int deleteByApp(@Param("appId") String appId);
}

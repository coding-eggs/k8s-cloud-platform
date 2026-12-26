package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformPipelineRunLog;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 运行日志的读写（表 {@code platform_pipeline_run_log}）。
 *
 * <p>⚠️ 唯一索引是 {@code (run_id, node_name)} —— 归档重投时**不重写**（先查再插，或靠
 * ON DUPLICATE KEY）。日志行只增不减，删只在保留清理与「连带删运行」时发生。
 */
@Repository
public interface PlatformPipelineRunLogMapper {

    /**
     * 写入一条流水线运行日志。
     *
     * @param log 运行日志
     * @return 受影响的行数
     */
    int insert(PlatformPipelineRunLog log);

    /**
     * 查询指定流水线运行的日志。
     *
     * @param runId 流水线运行 ID
     * @return 符合条件的记录列表
     */
    List<PlatformPipelineRunLog> listByRunId(@Param("runId") String runId);

    /**
     * 删除单次运行的日志。运行与日志的连带删除由调用方负责。
     *
     * @param runId 流水线运行记录 ID
     * @return 删除的节点日志行数
     */
    int deleteByRunId(@Param("runId") String runId);

    /**
     * 保留清理时批量删除日志，调用方随后删除运行记录。
     *
     * @param runIds 待清理的流水线运行记录 ID 列表，不能为空
     * @return 删除的节点日志行数
     */
    int deleteByRunIds(@Param("runIds") List<String> runIds);

    /**
     * 查询运行中指定节点的日志，供取消前补采时判断是否已有归档。
     *
     * @param runId 流水线运行记录 ID
     * @param nodeName 流水线节点名称
     * @return 匹配的节点日志，未找到时为 {@code null}
     */
    PlatformPipelineRunLog selectByRunIdAndNode(@Param("runId") String runId,
                                                @Param("nodeName") String nodeName);
}

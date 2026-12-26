package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAuditLog;
import com.coding.data.models.system.PlatformAuditLogQuery;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/**
 * 审计日志读写。三操作：写入 / 条件查询（含游标）/ 按时间范围删除。
 *
 * <p>没有 update 与单条 get：审计记录**只追加不改**；列表本就返回全部字段，
 * 详情由前端行展开，不需要单条端点。
 */
@Repository
public interface PlatformAuditLogMapper {

    /**
     * 写入一条审计日志。
     *
     * @param record 审计日志记录
     * @return 受影响的行数
     */
    int insert(PlatformAuditLog record);

    /**
     * 查询执行关联的最近一条成功提交审计记录，排除取消操作。
     *
     * @param executionId 发布执行 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAuditLog latestSubmission(@Param("executionId") String executionId);

    /**
     * 按查询条件筛选审计日志。
     *
     * @param query 筛选条件
     * @return 符合条件的记录列表
     */
    List<PlatformAuditLog> query(PlatformAuditLogQuery query);

    /**
     * 按发生时间删除审计日志，两个时间边界都未指定时会删除全部记录。
     *
     * @param from 审计事件发生时间下界（含），传 {@code null} 时不限下界
     * @param to 审计事件发生时间上界（不含），传 {@code null} 时不限上界
     * @return 删除的审计记录数
     */
    int deleteByTimeRange(@Param("from") Date from, @Param("to") Date to);

}

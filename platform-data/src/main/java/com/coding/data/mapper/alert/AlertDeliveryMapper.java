package com.coding.data.mapper.alert;

import com.coding.data.models.alert.AlertDelivery;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 通过 MyBatis 映射访问告警投递记录。 */
@Repository
public interface AlertDeliveryMapper {

    /**
     * 幂等领取，只为当前集群、仍处于指定状态的事件插入记录。
     *
     * @param d 待领取的投递记录，以告警事件、渠道和告警状态组合去重
     * @return 新插入的行数，重复领取、事件不存在或状态过期时为 0
     */
    int insertIfAbsent(AlertDelivery d);

    /**
     * 将投递记录标记为已发送。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int markSent(@Param("id") Long id);

    /**
     * 记录投递失败原因和尝试次数。
     *
     * @param id 记录 ID
     * @param error 错误信息
     * @param attempts 尝试次数
     * @return 受影响的行数
     */
    int markFailed(@Param("id") Long id, @Param("error") String error,
                   @Param("attempts") Integer attempts);

    /**
     * 按告警事件批量查询最近的投递记录。
     *
     * @param eventIds 告警事件 ID 集合
     * @return 符合条件的记录列表
     */
    List<AlertDelivery> selectLatestByEventIds(@Param("eventIds") List<Long> eventIds);

    /**
     * 复核待发送记录和告警当前状态，供同组邮件首次发送及重试前过滤失效事件。
     *
     * @param clusterId 本批告警所属集群
     * @param ids 投递主键集合
     * @return 仍然待发且事件状态一致的投递主键
     */
    List<Long> sendableIds(@Param("clusterId") String clusterId, @Param("ids") List<Long> ids);

    /**
     * 按主键分批读取超过宽限期的候选记录，取得事件锁后再更新。
     *
     * @param before 仅检查早于该时刻的记录
     * @param afterId 上一页末条主键，首轮为零
     * @param limit 单页条数
     * @return 按主键升序排列的待确认投递记录
     */
    List<AlertDelivery> stalePending(@Param("before") Date before, @Param("afterId") long afterId,
                                     @Param("limit") int limit);

    /**
     * 标记已失去执行者且无法确认结果的投递，不覆盖已有终态。
     *
     * @param id 投递主键
     * @param before 本轮宽限期截止时间
     * @param reason 对用户展示的固定提示
     * @return 满足条件并更新的记录数
     */
    int markUnknown(@Param("id") long id, @Param("before") Date before, @Param("reason") String reason);
}

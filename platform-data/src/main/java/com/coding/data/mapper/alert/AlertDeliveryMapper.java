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
     * 幂等领取：唯一键已存在时不插入、返回 0
     *
     * @param d 待领取的投递记录，以告警事件、渠道和告警状态组合去重
     * @return 新插入的行数，重复领取时为 0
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
     * 启动兜底：把**中断在 PENDING** 的投递标成 FAILED。
     *
     * <p>为什么必须有：投递记录的唯一键 `(event_id, channel_code, alert_status)` 同时是去重键。
     * 发送途中进程重启 → 该行永远 PENDING，而之后 Alertmanager 每一次重推都会被
     * `insertIfAbsent=0` 挡掉 —— **这条告警的邮件永久丢失**，列表却一直显示「发送中」。
     * 标成 FAILED 至少让「没发出去」看得见。
     *
     * @param before 仅处理创建时间早于此时刻的待投递记录
     * @param error 写入投递记录的失败原因
     * @return 从 PENDING 标记为 FAILED 的记录数
     */
    int failStalePending(@Param("before") Date before, @Param("error") String error);
}

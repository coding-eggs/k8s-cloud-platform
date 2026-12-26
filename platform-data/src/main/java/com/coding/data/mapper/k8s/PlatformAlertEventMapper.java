package com.coding.data.mapper.k8s;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Collection;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.data.models.k8s.PlatformAlertEventQuery;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 通过 MyBatis 映射访问告警事件记录。 */
@Repository
public interface PlatformAlertEventMapper {
    /**
     * 幂等写入：幂等键 (cluster_id, fingerprint, starts_at) 命中则更新状态/结束时间等可变字段。
     * <p>Alertmanager 至少一次投递，同一次 firing 会话会被推很多遍；resolve 也走这里。
     *
     * @param event 本次推送的告警事件，按集群标识、指纹和开始时间定位告警会话
     * @return 数据库报告的受影响行数，告警事件主键需按会话另行查询
     */
    int upsert(PlatformAlertEvent event);

    /**
     * 按集群定位告警恢复查询的监控端点。
     *
     * @param clusterId 集群标识
     * @param prometheusUrl 查询告警规则的 Prometheus 地址
     */
    record RecoveryTarget(String clusterId, String prometheusUrl) {}
    /**
     * 仍处于触发状态的告警周期。
     *
     * @param id 告警记录标识
     * @param alertname 告警名称
     * @param labels 告警标签
     * @param startsAt 本次告警开始时间
     * @param receivedAt 告警接收时间
     * @param nextStart 下一次告警开始时间
     */
    record FiringEpisode(long id, String alertname, String labels, Date startsAt, Date receivedAt, Date nextStart) {}

    /**
     * 仅扫描已配置 Prometheus 且有待核对告警的启用集群。
     *
     * @param cutoff 候选告警的接收时间和开始时间均须早于此时刻
     * @return 包含待核对告警的集群标识及对应的 Prometheus 地址
     */
    List<RecoveryTarget> recoveryTargets(@Param("cutoff") Date cutoff);

    /**
     * 按游标分批读取仍在触发的告警。
     *
     * @param clusterId 集群 ID
     * @param cutoff 时间截止点
     * @param afterId 分页起始 ID
     * @param limit 每页最多返回的记录数
     * @return 符合条件的记录列表
     */
    List<FiringEpisode> firingPage(@Param("clusterId") String clusterId, @Param("cutoff") Date cutoff,
                                   @Param("afterId") long afterId, @Param("limit") int limit);

    /**
     * 核对期间有新推送、已恢复或集群配置已改变时放弃本轮更新。
     *
     * @param target 核对时使用的集群标识及 Prometheus 地址
     * @param episode 待恢复的告警会话，按主键、接收时间和开始时间核对
     * @param confirmedAt 写入告警结束时间的恢复确认时刻
     * @return 标记为已恢复的记录数，更新条件不再满足时为 0
     */
    int resolveIfUnchanged(@Param("target") RecoveryTarget target, @Param("episode") FiringEpisode episode,
                           @Param("confirmedAt") Date confirmedAt);

    /**
     * 按查询条件筛选告警事件。
     *
     * @param query 筛选条件
     * @return 符合条件的记录列表
     */
    List<PlatformAlertEvent> query(PlatformAlertEventQuery query);

    /**
     * 按 ID 删除告警事件。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") Long id);

    /**
     * 查询并锁定归属条件匹配的告警事件。
     *
     * @param id 记录 ID
     * @param tenantId 租户 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAlertEvent lockEvent(@Param("id") long id, @Param("tenantId") String tenantId);

    /**
     * 告警处理人、动作和备注。
     *
     * @param actor 处理人
     * @param kind 处理操作类型
     * @param note 处理备注
     * @param createdAt 创建时间
     */
    @Schema(description = "单次告警处理的操作人、动作与备注")
    record HandlingEntry(
            @Schema(description = "处理人") String actor,
            @Schema(description = "处理操作类型") String kind,
            @Schema(description = "处理备注") String note,
            @Schema(description = "创建时间") Date createdAt) {}

    /**
     * 查询告警事件的处理记录。
     *
     * @param id 记录 ID
     * @return 符合条件的记录列表
     */
    List<HandlingEntry> handling(@Param("id") long id);

    /**
     * 为告警事件追加处理记录。
     *
     * @param id 记录 ID
     * @param actor 操作人
     * @param kind 类型
     * @param note 处理说明
     */
    void addHandling(@Param("id") long id, @Param("actor") String actor, @Param("kind") String kind, @Param("note") String note);

    /**
     * 自检回收用：按告警名找最近写入的行（Task 18 的 self-test 用它删掉刚投的那条）。
     *
     * @param clusterId 自检告警所在集群标识
     * @param alertname 自检使用的告警名称
     * @return 命中记录的主键，按主键降序最多返回 20 条
     */
    List<Long> findIdsByAlertname(@Param("clusterId") String clusterId,
                                  @Param("alertname") String alertname);

    /**
     * 按幂等键回查一行 —— **投递引擎要的 id 只能这么拿**。
     * <p>MySQL 的 {@code ON DUPLICATE KEY UPDATE} 只在"真插入"时回填自增 id；
     * 重推命中已有行时返回 0、id 仍是 null。投递记录按 {@code event_id} 去重，没 id 就没法记。
     *
     * @param clusterId 告警所在集群标识
     * @param fingerprint 告警指纹
     * @param startsAt 本次告警会话的开始时间
     * @return 匹配的告警事件，未找到时返回 {@code null}
     */
    PlatformAlertEvent selectByEpisode(@Param("clusterId") String clusterId,
                                       @Param("fingerprint") String fingerprint,
                                       @Param("startsAt") Date startsAt);

    /**
     * 概览计数。租户视图还须按告警发生时间核对当前分配。
     *
     * @param clusterId 限定的集群标识，传入 {@code null} 时不限制集群
     * @param namespaces 限定的命名空间集合，传入 {@code null} 时不限，空集合时无结果
     * @param tenantId 租户标识，非空时要求当前有效分配的创建时间不晚于告警开始时间
     * @return 按命名空间和严重级别分组的触发中告警数，排除 Watchdog
     */
    List<NamespaceSeverityCount> countFiringByNamespace(@Param("clusterId") String clusterId,
                                                       @Param("namespaces") Collection<String> namespaces,
                                                       @Param("tenantId") String tenantId);

    /**
     * 按命名空间与严重程度分组的告警数量。
     *
     * @param namespace 命名空间名称
     * @param severity 告警严重级别
     * @param count 对应级别的告警数量
     */
    record NamespaceSeverityCount(String namespace, String severity, long count) {}
}

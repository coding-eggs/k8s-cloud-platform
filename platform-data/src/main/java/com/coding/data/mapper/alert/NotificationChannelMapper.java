package com.coding.data.mapper.alert;

import com.coding.data.models.alert.NotificationChannel;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问通知渠道记录。 */
@Repository
public interface NotificationChannelMapper {

    /**
     * 查询通知渠道列表。
     *
     * @return 符合条件的记录列表
     */
    List<NotificationChannel> selectAll();

    /**
     * 按编码查询通知渠道。
     *
     * @param code 编码
     * @return 匹配的记录，未找到时为 {@code null}
     */
    NotificationChannel selectByCode(@Param("code") String code);

    /** 规则编辑页候选：全局 + 本租户，且 enabled=1 */
    List<NotificationChannel> selectAvailable(@Param("tenantId") String tenantId);

    /** 该租户的默认渠道（tenant_id 精确匹配且 is_default=1）；是否启用由 service 判定 */
    NotificationChannel selectTenantDefault(@Param("tenantId") String tenantId);

    /** 全局默认渠道（tenant_id is null 且 is_default=1）；是否启用由 service 判定 */
    NotificationChannel selectGlobalDefault();

    /**
     * 写入一条通知渠道。
     *
     * @param c 通知渠道记录
     * @return 受影响的行数
     */
    int insert(NotificationChannel c);

    /**
     * 按渠道编码更新通知配置。
     *
     * @param c 通知渠道记录
     * @return 受影响的行数
     */
    int updateByCode(NotificationChannel c);

    /**
     * 按编码删除通知渠道。
     *
     * @param code 编码
     * @return 受影响的行数
     */
    int deleteByCode(@Param("code") String code);

    /** 把同一租户维度（tenantId 为 null 时清全局）的默认标记全部清掉 */
    int clearDefault(@Param("tenantId") String tenantId);
}

package com.coding.data.mapper.alert;

import com.coding.data.models.alert.RuleNotify;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

/** 通过 MyBatis 映射访问规则与通知渠道关联记录。 */
@Repository
public interface RuleNotifyMapper {

    /**
     * 按集群、命名空间和规则名查询通知绑定。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @param ruleName 规则名称
     * @return 匹配的记录，未找到时为 {@code null}
     */
    RuleNotify selectByRule(@Param("clusterId") String clusterId,
                            @Param("namespace") String namespace,
                            @Param("ruleName") String ruleName);

    /**
     * 新增规则通知绑定，遇到重复键时更新已有记录。
     *
     * @param r 规则通知绑定记录
     * @return 受影响的行数
     */
    int upsert(RuleNotify r);

    /**
     * 解除指定集群和命名空间下规则的通知绑定。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @param ruleName 规则名称
     * @return 受影响的行数
     */
    int deleteByRule(@Param("clusterId") String clusterId,
                     @Param("namespace") String namespace,
                     @Param("ruleName") String ruleName);

    /**
     * 删除渠道前的引用检查
     *
     * @param channelCode 待检查的通知渠道编码
     * @return 引用该渠道的规则通知绑定数
     */
    int countByChannel(@Param("channelCode") String channelCode);
}

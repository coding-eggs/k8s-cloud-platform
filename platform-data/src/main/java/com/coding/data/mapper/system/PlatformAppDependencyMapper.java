package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppDependency;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 应用的依赖（表 platform_app_dependency）。 */
@Repository
public interface PlatformAppDependencyMapper {

    /**
     * 查询指定应用的应用依赖。
     *
     * @param appId 应用 ID
     * @return 符合条件的记录列表
     */
    List<PlatformAppDependency> selectByApp(@Param("appId") String appId);

    /**
     * 查询并锁定指定应用的应用依赖。
     *
     * @param appId 应用 ID
     * @return 符合条件的记录列表
     */
    List<PlatformAppDependency> selectByAppForUpdate(@Param("appId") String appId);

    /**
     * 按应用 ID 和业务键查询应用依赖。
     *
     * @param appId 应用 ID
     * @param depKey 应用内的依赖键
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAppDependency selectByKey(@Param("appId") String appId, @Param("depKey") String depKey);

    /**
     * 写入一条应用依赖。
     *
     * @param record 应用依赖记录
     * @return 受影响的行数
     */
    int insert(PlatformAppDependency record);

    /**
     * 按 ID 更新应用依赖。
     *
     * @param record 应用依赖记录
     * @return 受影响的行数
     */
    int updateById(PlatformAppDependency record);

    /**
     * 按 ID 删除应用依赖。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") Long id);

    /**
     * 初始化开始：把状态置 RUNNING 并清掉上次日志（updateById 不能置空列，所以单独一条）。
     * 已经是 RUNNING 时返回 0，调用方据此拒绝并发执行。
     */
    int startInit(@Param("id") Long id, @Param("attempt") String attempt);

    /** 出队时一次性领取自己的任务，刷新执行超时的起点。 */
    int claimQueuedInit(@Param("id") Long id, @Param("queued") String queued, @Param("attempt") String attempt);

    /** 仅当前尝试可写回；hash 为空时保留上次成功的摘要。 */
    int finishInit(@Param("id") Long id, @Param("attempt") String attempt, @Param("status") String status,
                   @Param("hash") String hash, @Param("log") String log);

    /**
     * 将超时的依赖初始化任务标记为失败。
     *
     * @param message 结果说明
     * @return 受影响的行数
     */
    int failStaleInit(@Param("message") String message);
}

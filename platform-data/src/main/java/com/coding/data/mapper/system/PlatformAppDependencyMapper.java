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
     * 启动依赖初始化，写入本次排队标识并清空上次日志。调用方依据更新行数拒绝并发初始化。
     *
     * @param id 应用依赖记录 ID
     * @param attempt 本次初始化的排队标识
     * @return 更新的行数，记录不存在或已在初始化时为 0
     */
    int startInit(@Param("id") Long id, @Param("attempt") String attempt);

    /**
     * 出队时一次性领取自己的任务，刷新执行超时的起点。
     *
     * @param id 应用依赖记录 ID
     * @param queued 入队时写入的尝试标识
     * @param attempt 领取成功后替换排队标识的执行标识
     * @return 更新的行数，任务已超时、状态或排队标识不匹配时为 0
     */
    int claimQueuedInit(@Param("id") Long id, @Param("queued") String queued, @Param("attempt") String attempt);

    /**
     * 仅允许持有当前尝试标识的任务写回初始化结果，并清除尝试标识。
     *
     * @param id 应用依赖记录 ID
     * @param attempt 当前持有的排队或执行标识
     * @param status 初始化结果状态
     * @param hash 初始化内容的摘要，传 {@code null} 时保留原值
     * @param log 本次初始化的结果日志
     * @return 更新的行数，记录已不在运行中或尝试标识不匹配时为 0
     */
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

package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppDependency;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 应用的依赖（表 platform_app_dependency）。 */
@Repository
public interface PlatformAppDependencyMapper {

    List<PlatformAppDependency> selectByApp(@Param("appId") String appId);

    List<PlatformAppDependency> selectByAppForUpdate(@Param("appId") String appId);

    PlatformAppDependency selectByKey(@Param("appId") String appId, @Param("depKey") String depKey);

    int insert(PlatformAppDependency record);

    int updateById(PlatformAppDependency record);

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

    int failStaleInit(@Param("message") String message);
}

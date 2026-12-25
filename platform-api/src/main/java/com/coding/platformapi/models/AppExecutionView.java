package com.coding.platformapi.models;

import java.util.Date;

/**
 * 发布执行的进度。
 *
 * @param id 执行记录标识
 * @param appId 应用标识
 * @param releaseNo 关联发布版本号
 * @param status 执行状态
 * @param stage 执行阶段
 * @param message 执行结果说明
 * @param startedBy 发起人
 * @param startedAt 开始时间
 * @param finishedAt 结束时间
 * @param releaseType 发布类型
 */
public record AppExecutionView(Long id, String appId, Integer releaseNo, String status, String stage,
                               String message, String startedBy, Date startedAt, Date finishedAt,
                               /** 所属发布的类型：NORMAL / ROLLBACK / OFFLINE */
                               String releaseType) {
}

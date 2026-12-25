package com.coding.platformapi.models;

import java.util.Date;

/**
 * 发布过程日志的一行；message 可能多行（健康检查逐对象 / 逐 Pod 列出）。
 *
 * @param id 日志记录标识
 * @param stage 执行阶段
 * @param level 日志级别
 * @param message 日志内容
 * @param createdAt 创建时间
 */
public record AppExecutionLogView(Long id, String stage, String level, String message, Date createdAt) {
}

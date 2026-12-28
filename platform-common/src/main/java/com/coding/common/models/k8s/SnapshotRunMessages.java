package com.coding.common.models.k8s;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 快照任务的公开提示。执行面、运行历史和失败通知共用同一组文案。
 * 旧记录中可能有驱动、调度器或通知渠道返回的原文，只保留能确认来源的业务信息。
 */
public final class SnapshotRunMessages {
    public static final String SOURCE_PVC_UNAVAILABLE = "源 PVC 已更换、删除或未绑定";
    public static final String SNAPSHOT_DELETED = "本次快照已删除";
    public static final String CLASS_MISSING = "快照类不存在";
    public static final String STORAGE_MISSING = "无法确认快照使用的存储类，请检查存储配置";
    public static final String DRIVER_MISMATCH = "存储类与快照驱动不匹配，请检查快照类配置";
    public static final String SNAPSHOT_CHANGED = "快照已变化或正在删除";
    public static final String DRIVER_FAILED = "存储驱动创建快照失败，请检查存储服务";
    public static final String INVALID_SOURCE = "源快照已删除或 UID 改变";
    public static final String NOT_READY = "源快照未就绪";
    public static final String NOT_BOUND = "快照尚未绑定内容";
    public static final String CONTENT_CHANGED = "快照内容归属已变更";
    public static final String BLOCK_VOLUME = "暂不支持块卷读取验证";
    public static final String PVC_DELETED = "验证 PVC 已删除";
    public static final String INVALID_SIZE = "验证卷容量必须大于零且不小于快照大小";
    public static final String PVC_CHANGED = "验证 PVC 状态或来源已变更";
    public static final String PVC_LOST = "验证 PVC 已丢失绑定（Lost），无法读取恢复卷";
    public static final String POD_DELETED = "验证 Pod 已删除";
    public static final String READER_CHANGED = "验证 Pod 挂载或读取命令与预期不符";
    public static final String POD_FAILED = "验证 Pod 运行失败，请检查 Pod 事件";
    public static final String READER_FAILED = "验证容器读取失败";
    public static final String IMAGE_PENDING = "验证容器镜像拉取失败，请检查镜像及拉取权限";
    public static final String READER_PENDING = "等待验证容器启动";
    public static final String POD_PENDING = "验证 Pod 暂时无法调度，请检查资源和调度条件";

    public static final String PLAN_CHANGED = "快照计划不存在或空间分配已变更";
    public static final String NAMESPACE_CHANGED = "命名空间身份已改变或正在删除";
    public static final String ALLOCATION_EXPIRED = "原空间分配已失效";
    public static final String TENANT_DISABLED = "租户已停用";
    public static final String ACCESS_REVOKED = "创建人已失去当前空间的操作权限";
    public static final String UNPROVEN = "无法确认资源归属，已保留资源，请联系管理员核对";
    public static final String FORBIDDEN = "访问集群资源的权限不足";
    public static final String CLUSTER_FAILED = "集群资源操作失败，请检查集群状态";
    public static final String PENDING = "等待下一轮检查快照任务结果";
    public static final String FAILED = "快照任务执行失败，请联系管理员核对运行记录";
    public static final String SKIPPED = "计划暂停期间跳过";
    public static final String VERIFIED = "验证容器已只读挂载并读取目录";
    public static final String READY = "快照已就绪";
    public static final String CHANNEL_UNAVAILABLE = "通知渠道已停用或归属已变更";
    public static final String DELIVERY_FAILED = "通知投递失败，请检查通知渠道配置";

    private static final String TIMEOUT = "等待集群结果超时";
    private static final String CLEANUP = "\n清理";
    private static final String REVIEW = "已转人工核对：";
    private static final String RETRY = "待重试：";
    private static final Pattern EXIT_CODE = Pattern.compile("^验证容器读取失败，退出码 (-?[0-9]{1,10})(?=\\s|$)");
    private static final Set<String> KNOWN = Set.of(
            SOURCE_PVC_UNAVAILABLE, SNAPSHOT_DELETED, CLASS_MISSING, STORAGE_MISSING, DRIVER_MISMATCH,
            SNAPSHOT_CHANGED, DRIVER_FAILED, PENDING,
            INVALID_SOURCE, NOT_READY, NOT_BOUND, CONTENT_CHANGED, BLOCK_VOLUME,
            PVC_DELETED, INVALID_SIZE, PVC_CHANGED, PVC_LOST, POD_DELETED, READER_CHANGED, POD_FAILED, READER_FAILED,
            IMAGE_PENDING, READER_PENDING, POD_PENDING, PLAN_CHANGED, NAMESPACE_CHANGED, ALLOCATION_EXPIRED,
            TENANT_DISABLED, ACCESS_REVOKED, UNPROVEN, FORBIDDEN, CLUSTER_FAILED, FAILED, SKIPPED, VERIFIED, READY);

    private SnapshotRunMessages() {
    }

    /** 不附带容器运行时提供的异常描述。 */
    public static String readerFailure(Integer code) {
        return code == null ? READER_FAILED : READER_FAILED + "，退出码 " + code;
    }

    /** 仅保留平台固定文案或读取进程的数字退出码，旧版退出码后附带的运行时详情不展示。 */
    public static String reason(String text) {
        if (text == null) {
            return FAILED;
        }
        if (KNOWN.contains(text)) {
            return text;
        }
        // 共享驱动检查和历史快照任务的提示中带有资源名，只返回对应的固定文案。
        if (text.startsWith("存储类 ") && text.endsWith(" 与快照驱动不匹配，请检查快照类配置")) {
            return DRIVER_MISMATCH;
        }
        if (text.startsWith("未找到存储类 ") || text.equals("无法确认快照所用的存储类")) {
            return STORAGE_MISSING;
        }
        if (text.startsWith("快照类不存在：")) {
            return CLASS_MISSING;
        }
        Matcher exit = EXIT_CODE.matcher(text);
        return exit.find() ? exit.group() : FAILED;
    }

    /** 仍在轮询的任务不使用终态失败提示，尚无诊断信息时保留空值。 */
    public static String pending(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        String hint = reason(message);
        return FAILED.equals(hint) ? PENDING : hint;
    }

    /** 最后一轮仍未完成时，仅附带可识别的等待原因。 */
    public static String timeout(String previous) {
        return IMAGE_PENDING.equals(previous) || READER_PENDING.equals(previous) || POD_PENDING.equals(previous)
                ? TIMEOUT + " " + previous : TIMEOUT;
    }

    /** 清理重试覆盖上次清理提示，保留原任务结果。 */
    public static String withCleanup(String previous, boolean review, String detail) {
        return outcome(previous) + CLEANUP + (review ? REVIEW : RETRY) + reason(detail);
    }

    /** 提取执行结果，剥离上次清理提示，避免每次重试重复追加。 */
    public static String outcome(String previous) {
        if (previous == null || previous.isBlank()) {
            return "";
        }
        String value = previous.split(CLEANUP, 2)[0];
        if (value.startsWith(TIMEOUT)) {
            return timeout(value.substring(TIMEOUT.length()).strip());
        }
        return reason(value);
    }

    /** 查询历史或发送通知时同时过滤执行和清理两个阶段的旧诊断信息。 */
    public static String display(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        String[] parts = message.split(CLEANUP, 2);
        if (parts.length == 2 && parts[1].startsWith(REVIEW)) {
            return withCleanup(parts[0], true, parts[1].substring(REVIEW.length()));
        }
        if (parts.length == 2 && parts[1].startsWith(RETRY)) {
            return withCleanup(parts[0], false, parts[1].substring(RETRY.length()));
        }
        return outcome(parts[0]);
    }

    /** 通知投递的历史异常可能包含收件人或连接信息。 */
    public static String noticeError(String error) {
        if (error == null || error.isBlank()) {
            return null;
        }
        return CHANNEL_UNAVAILABLE.equals(error) ? CHANNEL_UNAVAILABLE : DELIVERY_FAILED;
    }

    /** 上游异常消息和原因链可能包含凭据，日志只保留异常类型和原始调用栈。 */
    public static Exception forLog(Throwable error) {
        Exception sanitized = new Exception(error.getClass().getName());
        sanitized.setStackTrace(error.getStackTrace());
        return sanitized;
    }
}

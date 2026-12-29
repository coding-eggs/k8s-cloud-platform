package com.coding.common.exception;

import lombok.extern.slf4j.Slf4j;

/** 分离可展示的业务提示和技术故障诊断。日志只保留异常类型与定位用的栈帧。 */
@Slf4j
public final class FailureDiagnostics {

    private FailureDiagnostics() {
    }

    /** 用调用方确定的安全提示转换技术故障，保留原业务码。提示不得包含异常原文或上游响应。 */
    public static CloudPlatformException technical(EnumResponseType type, String message, Throwable failure) {
        RuntimeException diagnostic = diagnostic(failure);
        log.warn("操作失败，业务码={}", type.getCode(), diagnostic);
        return new CloudPlatformException(type.getCode(), message, diagnostic);
    }

    /** 对外记录沿用明确的业务异常文案，其余异常由当前步骤提供固定提示。 */
    public static String businessMessage(Throwable failure, String fallback) {
        if (failure instanceof CloudPlatformException business
                && business.getMsg() != null && !business.getMsg().isBlank()) {
            return business.getMsg();
        }
        return fallback;
    }

    /** 复制抛出位置，避免日志框架递归打印原消息、cause 或附带的 suppressed 异常。 */
    public static RuntimeException diagnostic(Throwable failure) {
        RuntimeException diagnostic = new RuntimeException(failure.getClass().getName());
        StackTraceElement[] frames = failure.getStackTrace();
        if (frames != null) {
            diagnostic.setStackTrace(frames);
        }
        return diagnostic;
    }
}

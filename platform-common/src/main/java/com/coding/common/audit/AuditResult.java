package com.coding.common.audit;

/**
 * 审计表 {@code platform_audit_log.result} 保存枚举名称。
 * 通用审计切面根据业务调用是否抛出异常判定成败，网关和 Pod 终端还可直接记录拒绝事件。
 */
public enum AuditResult {

    /** 业务方法正常返回，或 Pod 终端连接成功建立。 */
    SUCCESS,

    /** 业务方法抛出异常，或 Pod 终端连接建立失败。 */
    FAILED,

    /** 请求被拒绝，例如网关返回 403 或 Pod 终端建连时缺少必填参数。 */
    DENIED
}

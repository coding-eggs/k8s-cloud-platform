package com.coding.platformapi.credential;

/**
 * 一次测试连接的结果。
 *
 * @param ok           通过与否
 * @param message      给用户看的原因（**凭据类失败一律二义文案**，见 spec §5.4）
 * @param suggestedUrl 非空时表示「对端要求改用这个地址」（3xx 的 Location 剥出来的），
 *                     前端要提供一键填入，别让用户手工抄一个长 URL
 */
public record ProbeResult(boolean ok, String message, String suggestedUrl) {

    /** 构造连接成功的探测结果。 */
    public static ProbeResult pass() {
        return new ProbeResult(true, "连接成功", null);
    }

    /** 通过，但文案要说清**为什么算通过** —— 匿名档的 401 就是这样一种「通过」（spec §3.7）。 */
    public static ProbeResult pass(String message) {
        return new ProbeResult(true, message, null);
    }

    /** 保留探测失败原因。 */
    public static ProbeResult fail(String message) {
        return new ProbeResult(false, message, null);
    }

    /** 同时记录失败原因和探测地址。 */
    public static ProbeResult failWithUrl(String message, String suggestedUrl) {
        return new ProbeResult(false, message, suggestedUrl);
    }
}

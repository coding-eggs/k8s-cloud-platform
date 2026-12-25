package com.coding.k8sserver.chart;

/**
 * 一条检查结果。
 *
 * <p>BLOCK = 阻断安装；WARN = 只提示（管理员路径下的集群级对象 / hook）。
 * 跨命名空间永远 BLOCK —— 它不是"风险"，是"这份 chart 与目标位置不一致"。
 *
 * @param severity 违规严重程度
 * @param type 违规类型
 * @param object 触发违规的对象
 * @param message 违规原因说明
 */
public record Violation(String severity, String type, String object, String message) {

    public static final String BLOCK = "BLOCK";
    public static final String WARN = "WARN";

    /** 判断当前问题是否阻止继续处理。 */
    public boolean blocking() {
        return BLOCK.equals(severity);
    }

    /** 记录阻止继续操作的检查结果。 */
    public static Violation block(String type, String object, String message) {
        return new Violation(BLOCK, type, object, message);
    }

    /** 记录不阻断操作的警告。 */
    public static Violation warn(String type, String object, String message) {
        return new Violation(WARN, type, object, message);
    }
}

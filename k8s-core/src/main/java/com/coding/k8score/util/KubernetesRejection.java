package com.coding.k8score.util;

import io.fabric8.kubernetes.client.KubernetesClientException;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从集群响应提取可公开的拒绝原因，供执行面异常处理和流水线创建共用。
 *
 * @param message 含 HTTP 状态和排查方向的公开提示
 * @param rbacTarget 明确为 RBAC 拒绝时的授权目标，无法提取资源时使用 HTTP 状态，其他原因取空值
 */
public record KubernetesRejection(String message, String rbacTarget) {
    private static final Pattern FORBIDDEN_USER = Pattern.compile(
            "\\bUser \"[^\"]+\" cannot \\S+ (?:resource|path)\\b");

    private static final Pattern RESOURCE_RULE = Pattern.compile(
            "resource \"([a-z0-9./-]{1,253})\" in API group \"([a-z0-9.-]{0,253})\"");
    private static final Pattern DUPLICATE_PORT = Pattern.compile("duplicate nodePort: \\{(TCP|UDP|SCTP) (\\d{1,5})}");

    /** 原文仅用于区分授权、配额和准入失败。未知原因只报告状态，不拼接请求或响应。 */
    public static KubernetesRejection from(KubernetesClientException e) {
        String detail = e.getStatus() == null ? null : e.getStatus().getMessage();
        if (detail == null || detail.isBlank()) {
            detail = e.getMessage() == null ? "" : e.getMessage();
        }
        if (e.getCode() == 403 && FORBIDDEN_USER.matcher(detail).find()) {
            // 仅提取定位授权规则所需的资源名和 API 组，不输出用户身份或访问地址。
            Matcher rule = RESOURCE_RULE.matcher(detail);
            String target = rule.find() ? "resource " + rule.group(1) + "，apiGroup "
                    + (rule.group(2).isEmpty() ? "core" : rule.group(2)) : "HTTP 403";
            return new KubernetesRejection("集群拒绝了该操作（HTTP 403），请检查 RBAC 权限", target);
        }
        return new KubernetesRejection(clusterRejection(e.getCode(), detail), null);
    }

    /** 保留可直接用于修正表单的端口和拒绝类型，未知原因只返回状态。 */
    private static String clusterRejection(int status, String detail) {
        String prefix = status > 0 ? "集群拒绝了该操作（HTTP " + status + "）" : "集群操作失败，请检查集群连接";
        Matcher duplicate = DUPLICATE_PORT.matcher(detail);
        if (duplicate.find()) {
            return prefix + "，duplicate nodePort: {" + duplicate.group(1) + " " + duplicate.group(2) + "}";
        }
        if (status != 403) {
            return prefix;
        }
        if (detail.contains("exceeded quota")) {
            return prefix + "，请检查命名空间资源配额";
        }
        if (detail.contains("violates PodSecurity")) {
            return prefix + "，请检查 PodSecurity 安全策略";
        }
        if (detail.contains("admission webhook")) {
            return prefix + "，请检查准入 webhook 策略";
        }
        if (detail.contains("ValidatingAdmissionPolicy")) {
            return prefix + "，请检查 ValidatingAdmissionPolicy 准入策略";
        }
        return prefix;
    }
}

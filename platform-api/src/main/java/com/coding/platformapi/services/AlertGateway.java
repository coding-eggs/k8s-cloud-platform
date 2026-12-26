package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.net.URI;
import java.util.Arrays;
import java.util.List;

/** 校验告警网关配置并解析目标端点。 */
public final class AlertGateway {
    private AlertGateway() {}

    static List<String> endpoints(String configured) {
        if (configured == null || configured.isBlank()) {
            return List.of();
        }
        return Arrays.stream(configured.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .map(AlertGateway::validate).distinct().toList();
    }

    private static String validate(String url) {
        try {
            URI uri = URI.create(url);
            if (("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null && uri.getRawQuery() == null
                    && uri.getFragment() == null && "/api/alert/webhook".equals(uri.getRawPath())) {
                return url;
            }
        } catch (IllegalArgumentException ignored) {
            // Do not echo configuration containing credentials.
        }
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "请将 ALERT_GATEWAY_URLS 配置为完整的网关告警回调地址，路径为 /api/alert/webhook");
    }

    /**
     * 按本次表单、仍可用的历史地址、唯一候选地址的顺序确定告警回调目标。
     *
     * @param configured 平台配置的候选地址列表
     * @param requested 本次表单选择的地址
     * @param previous 历史安装快照中的地址
     * @return 已通过平台配置校验的回调地址
     * @throws CloudPlatformException 地址配置不合法或无法确定唯一目标
     */
    public static String resolve(String configured, String requested, String previous) {
        List<String> endpoints = endpoints(configured);
        if (endpoints.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请先在 platform-api 配置网关告警回调地址 ALERT_GATEWAY_URLS");
        }
        if (requested != null && !requested.isBlank()) {
            if (endpoints.contains(requested.trim())) {
                return requested.trim();
            }
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择已配置的网关告警回调地址");
        }
        // 本次未指定地址时，优先沿用仍在候选列表中的旧地址。仅有一个候选时可自动选择。
        if (previous != null && endpoints.contains(previous)) {
            return previous;
        }
        if (endpoints.size() == 1) {
            return endpoints.getFirst();
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "请选择该集群可以访问的网关告警回调地址");
    }
}

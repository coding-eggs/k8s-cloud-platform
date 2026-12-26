package com.coding.platformapi.middleware;

import java.util.List;

/**
 * 产品对外暴露规则，网关和 NodePort 由公共服务配置。
 *
 * @param endpoints 按页面展示顺序列出的可暴露端点
 * @param unsupportedReason 无法暴露时向用户说明的原因
 */
public record MiddlewareExposure(List<Endpoint> endpoints, String unsupportedReason) {

    /**
     * 可供网关或 NodePort 转发的集群内 Service 端口。
     *
     * @param key 暴露台账保存的端点键
     * @param label 页面显示名称
     * @param service 目标 Service 名称
     * @param port Service 端口
     * @param protocol 监听器协议，取 HTTP 或 TCP
     */
    public record Endpoint(String key, String label, String service, int port, String protocol) {
    }

    /**
     * 构造按页面顺序排列的端点列表。
     *
     * @param endpoints 当前模式允许的端点
     * @return 可供选择的端点
     */
    public static MiddlewareExposure supported(Endpoint... endpoints) {
        return new MiddlewareExposure(List.of(endpoints), null);
    }

    /**
     * 保留不支持原因，不提供可选端点。
     *
     * @param reason 当前产品或部署模式的限制
     * @return 空端点及限制说明
     */
    public static MiddlewareExposure unsupported(String reason) {
        return new MiddlewareExposure(List.of(), reason);
    }
}

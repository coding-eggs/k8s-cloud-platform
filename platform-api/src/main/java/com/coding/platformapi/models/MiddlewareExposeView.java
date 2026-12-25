package com.coding.platformapi.models;

import java.util.List;

/**
 * 中间件实例的对外访问方式。
 *
 * <p>unsupportedReason 非空 = 整个实例不支持（endpoints 为空）；gatewayUnavailableReason 非空 = 网关方式当前不可用
 * （端口池没配 / 组件未装 / Istio 组件变更中），NodePort 不受影响；unauthenticated = 实例没开鉴权，开暴露前要确认。
 *
 * @param unsupportedReason 不支持对外暴露的原因
 * @param gatewayUnavailableReason 网关不可用的原因
 * @param unauthenticated 是否缺少身份认证
 * @param endpoints 可对外暴露的端点
 */
public record MiddlewareExposeView(String unsupportedReason, String gatewayUnavailableReason, boolean unauthenticated,
                                   List<Endpoint> endpoints) {

    /**
     * mode：NONE / GATEWAY / NODEPORT；port：网关端口或 nodePort（NONE 为 null）；target：集群内 Service:端口。
     * programmed / conflicted / reason 只在 GATEWAY 时有（null = 状态未知）。
     *
     * @param key 端点键
     * @param label 端点显示名称
     * @param target 转发目标
     * @param protocol 访问协议
     * @param mode 暴露模式
     * @param port 暴露端口
     * @param programmed 是否已下发配置
     * @param conflicted 是否存在配置冲突
     * @param reason 端点状态原因
     */
    public record Endpoint(String key, String label, String target, String protocol, String mode, Integer port,
                           Boolean programmed, Boolean conflicted, String reason) {
    }
}

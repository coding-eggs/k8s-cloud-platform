package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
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
@Schema(description = "中间件实例的对外访问方式与可用端点")
public record MiddlewareExposeView(
        @Schema(description = "不支持对外暴露的原因") String unsupportedReason,
        @Schema(description = "网关不可用的原因") String gatewayUnavailableReason,
        @Schema(description = "是否缺少身份认证") boolean unauthenticated,
        @Schema(description = "可对外暴露的端点") List<Endpoint> endpoints) {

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
    @Schema(description = "中间件端点的暴露方式、端口与配置状态")
    public record Endpoint(
            @Schema(description = "端点键") String key,
            @Schema(description = "端点显示名称") String label,
            @Schema(description = "转发目标") String target,
            @Schema(description = "访问协议") String protocol,
            @Schema(description = "暴露模式") String mode,
            @Schema(description = "暴露端口") Integer port,
            @Schema(description = "是否已下发配置") Boolean programmed,
            @Schema(description = "是否存在配置冲突") Boolean conflicted,
            @Schema(description = "端点状态原因") String reason) {
    }
}

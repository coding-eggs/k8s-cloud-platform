package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.app.AppGatewayHttps;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 对外入口 Gateway CR 的下发参数（platform-api → k8s-server）。
 *
 * <p>由 Istio 组件安装成功后的收尾步骤调用：组件同时创建 Gateway CR，并把
 * {@code spec.addresses} 指向承载它的 Service —— 这层绑定以前要手工写，漏了就
 * {@code Programmed=False}（AddressNotUsable）。
 */
@Schema(description = "对外入口网关配置下发请求")
@Data
public class ExternalGatewayRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "命名空间名称")
    private String namespace;
    /** Gateway CR 名（平台固定 external-gateway） */
    @Schema(description = "Gateway CR 名（平台固定 external-gateway）")
    private String name;
    /** 承载它的 Service 名（同 namespace） */
    @Schema(description = "承载它的 Service 名（同 namespace）")
    private String serviceName;
    @Schema(description = "网关监听器配置")
    private List<GatewayListenerDTO> listeners;
    /** Istio 组件保存的应用入口设置，仅含域名与 Secret 名。 */
    @Schema(description = "Istio 组件保存的应用入口设置，仅含域名与 Secret 名")
    private AppGatewayHttps.Settings istioHttps;

    /**
     * true = 按名字**合并**进集群里已有的 Gateway（只增补/覆盖同名 listener，其余保留）；
     * false/空 = 整份替换（Istio 安装/重放时的行为，能顺带裁掉端口表里删掉的项）。
     *
     * <p>组件（Harbor / S3 这类）只带自己那一条 listener 来，用 merge=true —— 否则它们会把
     * Istio 的端口表整份覆盖掉。
     */
    @Schema(description = "true = 按名字合并进集群里已有的 Gateway（只增补/覆盖同名 listener，其余保留）； false/空 = 整份替换（Istio 安装/重放时的行为，能顺带裁掉端口表里删掉的项）")
    private Boolean merge;

    /**
     * 主 Gateway 的 {@code spec.allowedListeners} 放行哪些命名空间（matchLabels）。
     * 空 = 不写 allowedListeners（不接受任何 ListenerSet）；应用端口池启用时由 platform-api 传入。
     */
    @Schema(description = "主 Gateway 的 spec.allowedListeners 放行哪些命名空间（matchLabels）")
    private Map<String, String> allowedListenerLabels;
}

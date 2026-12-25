package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 应用端口池里的一个 listener（平台生成的命名空间 ListenerSet 用）。
 *
 * <p>platform-api 按端口分配表生成。HTTPS 的域名与证书由平台统一配置。
 */
@Schema(description = "应用入口端口池中的监听器配置")
@Data
public class IngressListenerDTO {
    /** 路由的 sectionName：HTTPS 使用 p&lt;端口&gt;-https，其余协议使用 p&lt;端口&gt; */
    @Schema(description = "路由的 sectionName：HTTPS 使用 p<端口>-https，其余协议使用 p<端口>")
    private String name;
    @Schema(description = "入口监听端口")
    private Integer port;
    /** HTTP / HTTPS / TCP */
    @Schema(description = "协议（HTTP / HTTPS / TCP）")
    private String protocol;
}

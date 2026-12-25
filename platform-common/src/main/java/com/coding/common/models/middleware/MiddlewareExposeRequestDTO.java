package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * platform-api → k8s-server：下发一个中间件端点的对外暴露对象（零业务：参数怎么给就怎么建）。
 *
 * <ul>
 *   <li>{@code mode=GATEWAY}：建 {@code protocol} 对应的路由（HTTP → HTTPRoute，TCP → TCPRoute），挂到
 *       {@code listenerSetName/sectionName}，backend = {@code serviceName:servicePort}；删另一种路由与 NodePort Service；</li>
 *   <li>{@code mode=NODEPORT}：建 NodePort Service（selector / targetPort 抄目标 Service），nodePort = {@code nodePort}；删路由；</li>
 *   <li>{@code mode=NONE}：三种对象都删。</li>
 * </ul>
 * 对象名 {@code <instanceName>-expose-<endpointKey>}，标签 {@code platform.coding/middleware-expose=<instanceName>}。
 * delete-all 只用 clusterId / namespace / instanceName / tenantId。
 */
@Schema(description = "中间件服务端点暴露配置请求")
@Data
public class MiddlewareExposeRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;

    @Schema(description = "实例名称")
    private String instanceName;

    @Schema(description = "端点键")
    private String endpointKey;

    /** NONE / GATEWAY / NODEPORT */
    @Schema(description = "模式（NONE / GATEWAY / NODEPORT）")
    private String mode;

    @Schema(description = "目标服务名称")
    private String serviceName;

    @Schema(description = "目标服务端口")
    private Integer servicePort;

    /** HTTP / TCP（GATEWAY 时） */
    @Schema(description = "HTTP / TCP（GATEWAY 时）")
    private String protocol;

    @Schema(description = "监听器集合名称")
    private String listenerSetName;

    @Schema(description = "监听器分段名称")
    private String sectionName;

    /** NODEPORT 时 */
    @Schema(description = "NODEPORT 时")
    private Integer nodePort;
}

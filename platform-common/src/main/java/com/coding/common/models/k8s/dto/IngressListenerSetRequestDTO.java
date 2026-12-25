package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 命名空间级 ListenerSet 的下发参数（platform-api → k8s-server）。
 *
 * <p>listeners 为空 = 删除该 ListenerSet，并从命名空间上去掉 {@link #namespaceLabels} 的键。
 * 主 Gateway 的 {@code allowedListeners} 只放行带这些标签的命名空间，所以打标签与 ListenerSet 同进同出。
 */
@Schema(description = "命名空间级入口监听器集合配置请求")
@Data
public class IngressListenerSetRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "命名空间名称")
    private String namespace;
    @Schema(description = "监听器集合名称")
    private String name;
    @Schema(description = "父资源命名空间")
    private String parentNamespace;
    @Schema(description = "父资源名称")
    private String parentName;
    @Schema(description = "命名空间标签")
    private Map<String, String> namespaceLabels;
    @Schema(description = "监听器配置列表")
    private List<IngressListenerDTO> listeners;
}

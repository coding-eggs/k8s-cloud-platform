package com.coding.platformapi.models;

import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 管理员确认卸载前看到的范围。只有检查通过才生成可回传的版本摘要。
 *
 * @param clusterId 目标集群标识
 * @param clusterName 目标集群名称
 * @param componentCode 组件编码
 * @param releases 按实际卸载顺序列出的固定发布
 * @param impact 卸载影响
 * @param retained 将保留的资源或数据
 * @param confirmRelease 管理员必须手工输入的发布名
 * @param revision 本次预检的版本摘要，阻断时为空
 * @param blockReason 无法卸载的原因，检查通过时为空
 */
@Schema(description = "集群组件卸载预检及确认范围")
public record ComponentUninstallPreview(
        @Schema(description = "目标集群标识") String clusterId,
        @Schema(description = "目标集群名称") String clusterName,
        @Schema(description = "组件编码") String componentCode,
        @Schema(description = "按实际卸载顺序列出的固定 Helm 发布") List<ComponentUninstallTarget> releases,
        @Schema(description = "卸载对集群及业务的影响") String impact,
        @Schema(description = "本次卸载保留的资源或数据") String retained,
        @Schema(description = "需手工输入并通过 editableValues.confirmRelease 提交的发布名") String confirmRelease,
        @Schema(description = "通过 editableValues.uninstallRevision 原样回传的预检版本，阻断时为空") String revision,
        @Schema(description = "未通过检查时的阻断原因，通过时为空") String blockReason) {

    /**
     * 卸载预检只接收集群和组件，发布及命名空间由平台确定。
     *
     * @param clusterId 目标集群标识
     * @param componentCode 组件编码
     */
    @Schema(name = "ComponentUninstallPreviewQuery", description = "组件卸载预检目标")
    public record Query(
            @Schema(description = "目标集群标识") String clusterId,
            @Schema(description = "组件编码") String componentCode) {}
}

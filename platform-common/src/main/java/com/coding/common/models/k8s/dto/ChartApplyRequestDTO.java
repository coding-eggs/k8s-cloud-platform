package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** {@code POST /chart/apply} 的请求体（安装与升级同一形状）。 */
@Schema(description = "Helm Chart 安装或升级请求")
@Data
public class ChartApplyRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "应用标识")
    private String appId;
    @Schema(description = "Helm 发布名称")
    private String releaseName;
    @Schema(description = "命名空间名称")
    private String namespace;
    @Schema(description = "是否启用严格检查")
    private boolean strict;
    /** true = 升级已有 release（渲染要带 --is-upgrade，见复审 I4） */
    @Schema(description = "true = 升级已有 release（渲染要带 --is-upgrade，见复审 I4）")
    private boolean upgrade;
    @Schema(description = "Chart 来源和版本信息")
    private ChartRefDTO chart;
    @Schema(description = "Chart 配置值")
    private String values;
    @Schema(description = "标签键值对")
    private Map<String, String> labels;
}

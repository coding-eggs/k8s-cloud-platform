package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 商店卡片（固定清单的一项 + 本集群的 Operator 状态与实例数）。 */
@Schema(description = "中间件目录中的产品与集群安装情况")
@Data
public class MiddlewareCatalogItemDTO {

    @Schema(description = "中间件产品编码")
    private String code;

    @Schema(description = "产品名称")
    private String name;

    @Schema(description = "描述信息")
    private String description;

    @Schema(description = "可选部署模式")
    private List<MiddlewareModeDTO> modes;

    /** 平台支持的可选版本（第一项为默认）；空 = 版本由实现固定，表单不展示版本字段 */
    @Schema(description = "平台支持的可选版本（第一项为默认）；空 = 版本由实现固定，表单不展示版本字段")
    private List<String> versions;

    /** true = 不走 Operator（chart 安装，如 Nacos），不受 Operator 就绪门控 */
    @Schema(description = "true = 不走 Operator（chart 安装，如 Nacos），不受 Operator 就绪门控")
    private boolean chartBacked;

    @Schema(description = "Operator 资源信息")
    private MiddlewareOperatorResources operatorResources;

    @Schema(description = "Operator 是否已安装")
    private boolean operatorInstalled;

    @Schema(description = "Operator 是否就绪")
    private boolean operatorReady;

    /** 是否可创建实例。部分副本就绪时为 true，operatorReady 仍为 false。 */
    @Schema(description = "是否可创建实例")
    private boolean operatorAvailable;

    @Schema(description = "Chart 版本")
    private String chartVersion;

    /** 集群里实际安装的 chart 版本（读不到为 null） */
    @Schema(description = "集群里实际安装的 chart 版本（读不到为 null）")
    private String installedChartVersion;

    /** 已安装且版本与平台目录不一致 = 有升级可做 */
    @Schema(description = "已安装且版本与平台目录不一致 = 有升级可做")
    private boolean upgradeAvailable;

    @Schema(description = "Operator 状态说明")
    private String operatorMessage;

    @Schema(description = "实例数量")
    private int instanceCount;
}

package com.coding.k8score.pipeline;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 一个内置节点暴露给前端的元数据。**前端靠它渲染属性面板** —— 加字段不用改前端。
 *
 * <p>⚠️ 它住在 k8s-core（而不是 platform-common）：字段与预设就是 {@link NodeField} /
 * {@link BuildPreset} 本身，重新声明一份等价的传输类型只会多出一处要同步的形状。
 * 端点在 k8s-server（`POST /pipelineruns/node-types`），platform-api 只做透传。
 *
 * @param type 节点类型标识
 * @param label 节点显示名称
 * @param description 节点用途说明
 * @param fields 表单字段定义
 * @param presets 可选构建预设
 * @param icon 节点图标
 * @param accent 节点强调色
 * @param summaryFields 摘要展示的字段
 */
@Schema(description = "流水线内置节点类型的表单、预设与展示信息")
public record PipelineNodeTypeView(
        @Schema(description = "节点类型标识") String type,
        @Schema(description = "节点显示名称") String label,
        @Schema(description = "节点用途说明") String description,
        @Schema(description = "表单字段定义") List<NodeField> fields,
        @Schema(description = "可选构建预设") List<BuildPreset> presets,
        @Schema(description = "节点图标") String icon,
        @Schema(description = "节点强调色") String accent,
        @Schema(description = "摘要展示的字段") List<String> summaryFields) {
}

package com.coding.platformapi.registry;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 浏览一层的结果。设计见 docs/development/image-registry.md §9.2。
 *
 * <p><b>面包屑由后端给、层级深度由方言定</b> —— 前端不认识任何层级名（Harbor 是
 * project→仓库→tag，Artifactory 是仓库→路径→artifact）。这是「加一档前端不用改」的关键。
 *
 * @param breadcrumb 从根到当前层的路径，供点击回跳
 * @param children   当前层的子节点
 */
@Schema(description = "镜像仓库当前路径的浏览结果")
public record BrowseResult(
        @Schema(description = "从根到当前层的路径，供点击回跳") List<Crumb> breadcrumb,
        @Schema(description = "当前层的子节点") List<Node> children) {

    /**
     * 面包屑的一节。{@code path} 是**累积**路径，点击即回到该层。
     *
     * @param label 导航项显示名称
     * @param path 导航项指向的路径
     */
    @Schema(description = "镜像仓库路径导航项")
    public record Crumb(
            @Schema(description = "导航项显示名称") String label,
            @Schema(description = "导航项指向的路径") List<String> path) {
    }

    /**
     * 当前层的一个节点。
     *
     * @param name 当前层节点名称
     * @param hasChildren 前端据此决定这一行能不能点进去
     * @param copyText    非空 = 这一行可「复制镜像地址」（叶子节点才有）
     * @param details     [{label, value}]，**前端表格的列由它决定**，不写死
     * @param badge       归属标记：Harbor 根层的项目是「公开读」还是「租户」；
     *                    其它层级与其它方言为 null（不要为了对齐硬塞空串）
     */
    @Schema(description = "镜像仓库当前层级的单个节点")
    public record Node(
            @Schema(description = "当前层节点名称") String name,
            @Schema(description = "前端据此决定这一行能不能点进去") boolean hasChildren,
            @Schema(description = "非空 = 这一行可「复制镜像地址」（叶子节点才有）") String copyText,
            @Schema(description = "节点详情展示项，每项包含标签和值") List<Detail> details,
            @Schema(description = "归属标记：Harbor 根层的项目是「公开读」还是「租户」； 其它层级与其它方言为 null（不要为了对齐硬塞空串）") String badge) {

        /** 老形状（无标记）：非项目层级与其它方言都用它。 */
        public Node(String name, boolean hasChildren, String copyText, List<Detail> details) {
            this(name, hasChildren, copyText, details, null);
        }
    }

    /**
     * 仓库浏览详情中的标签和值。
     *
     * @param label 详情项显示名称
     * @param value 详情项的值
     */
    @Schema(name = "BrowseResultDetail", description = "镜像仓库节点的单项展示信息")
    public record Detail(
            @Schema(description = "详情项显示名称") String label,
            @Schema(description = "详情项的值") String value) {
    }
}

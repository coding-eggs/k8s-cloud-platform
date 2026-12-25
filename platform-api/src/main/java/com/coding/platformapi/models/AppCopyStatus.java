package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 复制来源及待处理项。没有复制记录时两个来源字段均为 null，列表为空。
 *
 * @param sourceAppId 来源应用标识
 * @param sourceReleaseNo 来源发布版本号
 * @param items 资源绑定项
 */
@Schema(description = "应用复制的来源版本与待处理项")
public record AppCopyStatus(
        @Schema(description = "来源应用标识") String sourceAppId,
        @Schema(description = "来源发布版本号") Integer sourceReleaseNo,
        @Schema(description = "资源绑定项") List<Item> items) {
    /**
     * 列表同时包含必填绑定和复核提示。提示项可以没有 slotId。
     *
     * @param serviceKey 服务键
     * @param path 引用字段路径
     * @param kind 引用资源类型
     * @param logicalName 资源逻辑名称
     * @param productType 依赖产品类型
     * @param required 是否必须绑定
     * @param slotId 绑定槽位标识
     */
    @Schema(name = "AppCopyStatusItem", description = "应用复制后需要绑定或复核的资源引用")
    public record Item(
            @Schema(description = "服务键") String serviceKey,
            @Schema(description = "引用字段路径") String path,
            @Schema(description = "引用资源类型") String kind,
            @Schema(description = "资源逻辑名称") String logicalName,
            @Schema(description = "依赖产品类型") String productType,
            @Schema(description = "是否必须绑定") boolean required,
            @Schema(description = "绑定槽位标识") String slotId) {}
}

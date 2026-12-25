package com.coding.platformapi.models;

import java.util.List;

/**
 * 复制来源及待处理项。没有复制记录时两个来源字段均为 null，列表为空。
 *
 * @param sourceAppId 来源应用标识
 * @param sourceReleaseNo 来源发布版本号
 * @param items 资源绑定项
 */
public record AppCopyStatus(String sourceAppId, Integer sourceReleaseNo, List<Item> items) {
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
    public record Item(String serviceKey, String path, String kind, String logicalName,
                       String productType, boolean required, String slotId) {}
}

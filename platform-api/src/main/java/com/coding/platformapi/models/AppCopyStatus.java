package com.coding.platformapi.models;

import java.util.List;

/** 复制来源及待处理项。没有复制记录时两个来源字段均为 null，列表为空。 */
public record AppCopyStatus(String sourceAppId, Integer sourceReleaseNo, List<Item> items) {
    /** 列表同时包含必填绑定和复核提示。提示项可以没有 slotId。 */
    public record Item(String serviceKey, String path, String kind, String logicalName,
                       String productType, boolean required, String slotId) {}
}

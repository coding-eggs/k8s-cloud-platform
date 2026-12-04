package com.coding.platformapi.models;

import java.util.List;

public record AppCopyStatus(String sourceAppId, Integer sourceReleaseNo, List<Item> items) {
    public record Item(String serviceKey, String path, String kind, String logicalName,
                       String productType, boolean required, String slotId) {}
}

package com.coding.platformapi.middleware;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.platformapi.models.ObjectStorageBucketRef;
import com.coding.platformapi.services.ObjectStorageService;
import lombok.extern.slf4j.Slf4j;

/** 创建补偿和删除实例共用平台桶回收规则，清理失败时保留原操作结果。 */
@Slf4j
public final class MiddlewareBuckets {
    private MiddlewareBuckets() {
    }

    /**
     * 尝试回收平台管理的桶，失败时提示人工处理。
     *
     * @param objectStorage 平台对象存储服务
     * @param bucketId 台账中记录的平台桶标识
     * @param operator 操作人
     */
    public static void deleteQuietly(ObjectStorageService objectStorage, String bucketId, String operator) {
        try {
            ObjectStorageBucketRef ref = new ObjectStorageBucketRef();
            ref.setBucketId(bucketId);
            objectStorage.deleteBucket(ref, operator);
        } catch (RuntimeException e) {
            log.warn("删除 Milvus 对象存储桶 {} 失败（需在对象存储页手工清理）", bucketId, FailureDiagnostics.diagnostic(e));
        }
    }
}

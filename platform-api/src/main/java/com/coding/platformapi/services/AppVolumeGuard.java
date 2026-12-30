package com.coding.platformapi.services;

import com.coding.common.security.RestrictedResourceAccess;
import com.coding.common.security.BusinessResourcePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** 校验应用所用卷是否在允许范围内。 */
@Component
@RequiredArgsConstructor
public class AppVolumeGuard {
    private final RestrictedResourceAccess access;

    /** 在应用配置写入前检查卷使用限制。 */
    public void assertAllowed(Map<String, Object> desired) {
        if (desired == null || !(desired.get("volumes") instanceof List<?> volumes)) {
            return;
        }
        BooleanSupplier canManage = BusinessResourcePolicy.forOperation(access);
        for (Object volume : volumes) {
            if (!(volume instanceof Map<?, ?> v)) {
                continue;
            }
            String type = String.valueOf(v.get("type"));
            // 同一份配置中的多个受限卷共用本次查询，仅按当前操作人判断。
            BusinessResourcePolicy.checkVolume(v.get("name"), type, canManage);
        }
    }
}

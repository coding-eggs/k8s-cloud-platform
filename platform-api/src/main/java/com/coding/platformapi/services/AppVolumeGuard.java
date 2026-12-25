package com.coding.platformapi.services;

import com.coding.common.security.BusinessResourcePolicy;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 校验应用所用卷是否在允许范围内。 */
@Component
public class AppVolumeGuard {
    /** 在应用配置写入前检查卷使用限制。 */
    public void assertAllowed(Map<String, Object> desired) {
        if (desired == null || !(desired.get("volumes") instanceof List<?> volumes)) {
            return;
        }
        for (Object volume : volumes) {
            if (volume instanceof Map<?, ?> v) {
                BusinessResourcePolicy.checkVolume(v.get("name"), String.valueOf(v.get("type")));
            }
        }
    }
}

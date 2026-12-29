package com.coding.platformapi.services;

import com.coding.common.security.AppHostPathAccess;
import com.coding.common.security.BusinessResourcePolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 校验应用所用卷是否在允许范围内。 */
@Component
@RequiredArgsConstructor
public class AppVolumeGuard {
    private final AppHostPathAccess hostPaths;

    /** 在应用配置写入前检查卷使用限制。 */
    public void assertAllowed(Map<String, Object> desired) {
        if (desired == null || !(desired.get("volumes") instanceof List<?> volumes)) {
            return;
        }
        boolean hostPathChecked = false;
        for (Object volume : volumes) {
            if (!(volume instanceof Map<?, ?> v)) {
                continue;
            }
            String type = String.valueOf(v.get("type"));
            if (!"hostPath".equals(type)) {
                // 直接 NFS 和 CSI 内联卷继续要求平台视图代管。
                BusinessResourcePolicy.checkVolume(v.get("name"), type);
            } else if (!hostPathChecked) {
                // 同一份配置中的多个宿主机目录只复核一次发布人，不能跨操作复用。
                BusinessResourcePolicy.checkAppHostPath(v.get("name"), hostPaths.adminInTenantView());
                hostPathChecked = true;
            }
        }
    }
}

package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.security.AuthContext;
import com.coding.common.security.ControlPlaneScheduling;
import com.coding.platformapi.app.AppCanary;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 普通服务、灰度、复制和回滚都按当前身份检查控制面容忍。 */
@Component
@RequiredArgsConstructor
class AppControlPlaneGuard {
    private final AuthContext auth;

    void assertAllowed(Map<String, Map<String, Object>> services) {
        if (auth.isPlatformSide()) {
            return;
        }
        for (Map.Entry<String, Map<String, Object>> entry : services.entrySet()) {
            Map<String, Object> desired = entry.getValue();
            validate(entry.getKey(), desired);
            // 灰度版本有独立的调度配置，租户提交的两个版本都要通过控制面调度校验。
            AppCanary.Spec canary = AppCanary.of(desired);
            if (canary != null) {
                validate(entry.getKey() + "（灰度）", canary.desired());
            }
        }
    }

    private static void validate(String key, Map<String, Object> desired) {
        try {
            ControlPlaneScheduling.validate(desired);
        } catch (CloudPlatformException denied) {
            throw new CloudPlatformException(denied.getCode(), "服务 " + key + "：" + denied.getMessage());
        }
    }
}

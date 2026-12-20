package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.security.AuthContext;
import com.coding.common.security.ControlPlaneScheduling;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.platformapi.app.AppCanary;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 检查应用目标集群当前的调度策略。复制、回滚、晋级也不能沿用源集群或历史授权。 */
@Component
@RequiredArgsConstructor
class AppControlPlaneGuard {
    private final AuthContext auth;
    private final K8sClusterMapper clusters;

    void assertAllowed(String clusterId, Map<String, Map<String, Object>> services) {
        if (services.values().stream().noneMatch(AppControlPlaneGuard::hasScheduling)
                || auth.isPlatformSide()
                || Boolean.TRUE.equals(clusters.selectAllowTenantControlPlaneScheduling(clusterId))) {
            return;
        }
        for (var entry : services.entrySet()) {
            var desired = entry.getValue();
            validate(entry.getKey(), desired);
            var canary = AppCanary.of(desired);
            if (canary != null) {
                validate(entry.getKey() + "（灰度）", canary.desired());
            }
        }
    }

    private static boolean hasScheduling(Map<String, Object> desired) {
        return desired.containsKey("tolerations") || desired.containsKey("nodeSelector")
                || desired.containsKey("affinity") || desired.containsKey("nodeName") || desired.containsKey(AppCanary.KEY);
    }

    private static void validate(String key, Map<String, Object> desired) {
        try {
            ControlPlaneScheduling.validate(desired);
        } catch (CloudPlatformException denied) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "服务 " + key + "：" + denied.getMessage());
        }
    }
}

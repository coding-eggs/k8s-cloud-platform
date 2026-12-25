package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppObjectNames;
import com.coding.platformapi.app.AppSnapshot;

import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

/** 调用方持有目标命名空间分配行锁，直至新服务提交。 */
final class AppWorkloadNames {
    private AppWorkloadNames() {}

    /** 检查目标范围内的工作负载命名冲突。 */
    static void requireAvailable(PlatformAppServiceMapper services, String clusterId, String namespace,
                                 String appId, String slug, Collection<String> keys) {
        Set<String> requested = keys.stream().map(key -> AppObjectNames.objectName(slug, key)).collect(Collectors.toSet());
        for (PlatformAppServiceMapper.WorkloadClaim claim : services.listWorkloadClaims(clusterId, namespace, appId, slug, requested)) {
            if (claim.objectName() != null) {
                check(requested, claim.objectName());
            }
            if (claim.serviceKey() != null) {
                check(requested, AppObjectNames.objectName(claim.slug(), claim.serviceKey()));
            }
            // 线上快照里的服务名和灰度工作负载名也参与冲突检查。
            if (claim.snapshotJson() != null) {
                AppSnapshot live = AppSnapshot.parse(claim.snapshotJson());
                live.services().forEach((key, desired) -> {
                    check(requested, AppObjectNames.objectName(claim.slug(), key));
                    if (AppCanary.of(desired) != null) {
                        check(requested, AppObjectNames.objectName(claim.slug(), AppCanary.nodeKey(key)));
                    }
                });
            }
        }
    }

    private static void check(Set<String> requested, String name) {
        if (requested.contains(name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST,
                    "目标命名空间中其他应用已占用工作负载名 " + name + "，请更换应用名或服务名");
        }
    }
}

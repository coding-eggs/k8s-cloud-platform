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
        // 按发布时的实际命名规则生成待占用名称，避免仅比较服务键漏掉冲突。
        Set<String> requested = keys.stream().map(key -> AppObjectNames.objectName(slug, key)).collect(Collectors.toSet());
        for (PlatformAppServiceMapper.WorkloadClaim claim : services.listWorkloadClaims(clusterId, namespace, appId, slug, requested)) {
            if (claim.objectName() != null) {
                // 资源台账已记录的对象名直接参与冲突检查。
                check(requested, claim.objectName());
            }
            if (claim.serviceKey() != null) {
                // 草稿尚无实际对象时，按所属应用标识和服务键推导它将占用的名称。
                check(requested, AppObjectNames.objectName(claim.slug(), claim.serviceKey()));
            }
            // 线上快照里的服务名和灰度工作负载名也参与冲突检查。
            if (claim.snapshotJson() != null) {
                AppSnapshot live = AppSnapshot.parse(claim.snapshotJson());
                live.services().forEach((key, desired) -> {
                    // 线上稳定版即使已从草稿删除，仍要保留其实际对象名。
                    check(requested, AppObjectNames.objectName(claim.slug(), key));
                    if (AppCanary.of(desired) != null) {
                        // 仍在灰度的服务还要占用独立的灰度工作负载名。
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

package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.common.security.AuthContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 平台视图按入口授权。进入租户视图后，单空间查询与跨空间列表使用相同的有效分配条件。 */
@Service
@RequiredArgsConstructor
public class NamespaceAccessGuard {

    private final PlatformTenantNamespaceMapper allocationMapper;
    private final AuthContext auth;

    /**
     * 核对当前身份能否访问指定命名空间。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void assertAccessible(String clusterId, String namespace) {
        String tenantId = auth.hatTenantId();
        if (tenantId == null) {
            return;
        }
        if (allocationMapper.selectByTenantClusterNs(tenantId, clusterId, namespace) == null) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE,
                    "无权访问该命名空间：" + namespace);
        }
    }
}

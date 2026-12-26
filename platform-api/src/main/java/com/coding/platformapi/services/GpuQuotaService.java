package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Change;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Query;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.View;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sComponentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 管理命名空间 GPU 配额，保护名单只限制写入。 */
@Service
@RequiredArgsConstructor
public class GpuQuotaService {
    private final K8sComponentClient client;
    private final NamespaceProtectionProperties protection;

    /**
     * 读取命名空间各 GPU 规格的配额。
     *
     * @param query 集群和命名空间
     * @return 当前配额视图
     */
    public View read(Query query) {
        return client.gpuQuotas(query);
    }

    /**
     * 将 GPU 配额变更提交给执行面。
     *
     * @param change 包含命名空间 UID、修订版本和调整项的变更
     * @return 执行面返回的配额视图
     * @throws CloudPlatformException 目标命名空间受保护时，在调用执行面前拒绝变更
     */
    public View apply(Change change) {
        if (protection.isProtected(change.namespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "受保护的系统命名空间不可配置 GPU 配额");
        }
        return client.applyGpuQuotas(change);
    }
}

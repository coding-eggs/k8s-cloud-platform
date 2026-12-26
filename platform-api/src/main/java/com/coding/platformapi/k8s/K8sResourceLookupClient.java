package com.coding.platformapi.k8s;

import com.coding.common.models.k8s.dto.ResourceSearch.Query;
import com.coding.common.models.k8s.dto.ResourceSearch.Results;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;

/** 将单个命名空间的资源名称检索请求发往执行面。 */
@Component
@RequiredArgsConstructor
public class K8sResourceLookupClient {

    private final K8sServerGateway gateway;

    /**
     * 按名称检索 Pod 或工作负载。
     *
     * @param query 包含有效租户和单个命名空间的查询条件
     * @return 执行面返回的命中项及完整性标记
     */
    public Results names(Query query) {
        return gateway.exchange(HttpMethod.POST, "/resource-lookup/names", null, query,
                gateway.responseType(Results.class));
    }
}

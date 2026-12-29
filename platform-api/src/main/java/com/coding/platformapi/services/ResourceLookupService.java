package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ResourceSearch.Hit;
import com.coding.common.models.k8s.dto.ResourceSearch.Query;
import com.coding.common.models.k8s.dto.ResourceSearch.Results;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformApplication;
import com.coding.platformapi.k8s.K8sResourceLookupClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.coding.common.models.k8s.dto.ResourceSearch.order;

/** 按有效租户检索平台应用或集群资源，合并命中项并标记不完整的结果。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ResourceLookupService {

    private static final int MAX_NAMESPACES = 12;
    private static final int MAX_HITS = 20;
    private static final long SCAN_BUDGET_NANOS = TimeUnit.SECONDS.toNanos(3);

    private final AuthContext auth;
    private final PlatformTenantNamespaceMapper allocations;
    private final PlatformApplicationMapper apps;
    private final K8sResourceLookupClient client;

    /**
     * 在平台应用记录中按名称检索。
     *
     * @param query 集群、租户、可选命名空间与关键词
     * @return 保留应用标识的命中项和截断标记
     */
    public Results applications(Query query) {
        String term = query.term();
        String tenant = requireTenant(query);
        List<Hit> hits = new ArrayList<>();
        for (PlatformApplication app : apps.searchActive(tenant, query.clusterId(), query.namespace(), term)) {
            hits.add(new Hit(app.getName(), "Application", app.getNamespace(), app.getId()));
        }
        return results(term, hits, false, false);
    }

    /**
     * 在租户已分配的命名空间中检索 Pod。
     *
     * @param query 检索范围和关键词，资源类型由入口指定
     * @return 排序后的命中项及完整性标记
     */
    public Results pods(Query query) {
        return searchCluster(query, "Pod");
    }

    /**
     * 在租户已分配的命名空间中检索工作负载。
     *
     * @param query 检索范围和关键词，资源类型由入口指定
     * @return 排序后的命中项及完整性标记
     */
    public Results workloads(Query query) {
        return searchCluster(query, "Workload");
    }

    /** 租户视图以当前身份为准，只有平台视图可以在没有租户身份时使用请求指定的租户。 */
    private String requireTenant(Query query) {
        String tenant = auth.effectiveTenantId(query.tenantId());
        if (tenant == null || (auth.hatTenantId() == null && !auth.isPlatformSide())) {
            throw new IllegalArgumentException("请选择租户");
        }
        return tenant;
    }

    private Results searchCluster(Query query, String kind) {
        String term = query.term();
        // 当前租户优先，只有平台视图能使用请求中另行指定的租户。
        String tenant = requireTenant(query);
        // 以目标租户在该集群的分配为查询上限，显式指定的命名空间只能进一步收窄。
        List<String> spaces = allocations.listByTenantAndCluster(tenant, query.clusterId()).stream()
                .map(PlatformTenantNamespace::getNamespace)
                .filter(name -> query.namespace() == null || query.namespace().equals(name))
                .distinct().sorted().toList();
        List<Hit> hits = new ArrayList<>();
        boolean partial = false;
        boolean truncated = false;
        // 时间和数量上限只阻止发起后续查询，不中断已发出的请求。
        long deadline = System.nanoTime() + SCAN_BUDGET_NANOS;
        for (int i = 0; i < spaces.size(); i++) {
            if (i >= MAX_NAMESPACES || System.nanoTime() >= deadline) {
                truncated = true;
                break;
            }
            String namespace = spaces.get(i);
            try {
                // 每次只向执行面查询一个已分配空间，汇总时保留各子查询的截断标记。
                Results result = client.names(new Query(query.clusterId(), tenant, namespace, term, kind));
                hits.addAll(result.hits());
                truncated |= result.truncated();
            } catch (RuntimeException ex) {
                // 单个命名空间失败时保留已有命中项，继续检索其他命名空间。
                partial = true;
                log.warn("资源检索失败，集群={}，命名空间={}，资源类型={}，异常类型={}",
                        query.clusterId(), namespace, kind, ex.getClass().getSimpleName());
            }
        }
        return results(term, hits, truncated, partial);
    }

    /** 合并后再排序和限量，保留扫描提前结束或执行面截断的标记。 */
    private static Results results(String term, List<Hit> hits, boolean truncated, boolean partial) {
        return new Results(hits.stream().sorted(order(term)).limit(MAX_HITS).toList(),
                truncated || hits.size() > MAX_HITS, partial);
    }
}

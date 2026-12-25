package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.ResourceSearch.*;
import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformApplication;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.web.bind.annotation.*;
import java.util.ArrayList;
import java.util.List;

import static com.coding.common.models.k8s.dto.ResourceSearch.order;

/** 资源检索的管理面接口。 */
@Tag(name = "资源检索")
@RestController
@RequestMapping("/resource-lookup")
@RequiredArgsConstructor
public class ResourceLookupController {
    private final AuthContext auth;
    private final PlatformTenantNamespaceMapper allocations;
    private final K8sServerGateway cluster;
    private final PlatformApplicationMapper apps;

    /**
     * 按名称检索应用。
     *
     * @param q 查询条件
     * @return 统一响应，数据类型为 Results
     */
    @Operation(summary = "按名称检索应用")
    @PostMapping("/applications")
    public ResponseData<Results> applications(@RequestBody Query q) { return search(q,"Application"); }
    /**
     * 按名称检索 Pod。
     *
     * @param q 查询条件
     * @return 统一响应，数据类型为 Results
     */
    @Operation(summary = "按名称检索 Pod")
    @PostMapping("/pods")
    public ResponseData<Results> pods(@RequestBody Query q) { return search(q,"Pod"); }
    /**
     * 按名称检索工作负载。
     *
     * @param q 查询条件
     * @return 统一响应，数据类型为 Results
     */
    @Operation(summary = "按名称检索工作负载")
    @PostMapping("/workloads")
    public ResponseData<Results> workloads(@RequestBody Query q) { return search(q,"Workload"); }

    private ResponseData<Results> search(Query q, String kind) {
        String term = q.term();
        String tenant = auth.effectiveTenantId(q.tenantId());
        if (tenant == null || (auth.hatTenantId() == null && !auth.isPlatformSide())) {
            throw new IllegalArgumentException("请选择租户");
        }
        List<Hit> hits = new ArrayList<>();
        boolean partial = false;
        boolean truncated = false;
        if ("Application".equals(kind)) {
            for (PlatformApplication app : apps.searchActive(tenant, q.clusterId(), q.namespace(), term)) {
                hits.add(new Hit(app.getName(), kind, app.getNamespace(), app.getId()));
            }
        } else {
            List<String> spaces = allocations.listByTenantAndCluster(tenant,q.clusterId()).stream()
                    .map(a -> a.getNamespace()).filter(n -> q.namespace()==null || q.namespace().equals(n)).distinct().sorted().toList();
            // 每次查询前检查是否已查满 12 个空间或已用完 3 秒。到达上限时只停止发起后续查询。
            long deadline = System.nanoTime() + 3_000_000_000L;
            for (int i=0; i<spaces.size(); i++) {
                if (i >= 12 || System.nanoTime() >= deadline) { truncated = true; break; }
                try {
                    Results result = cluster.exchange(HttpMethod.POST,"/resource-lookup/names",null,
                            new Query(q.clusterId(),tenant,spaces.get(i),term,kind),cluster.responseType(Results.class));
                    hits.addAll(result.hits());
                    truncated |= result.truncated();
                } catch (RuntimeException ex) { partial = true; }
            }
        }
        // partial 表示有空间查询失败。truncated 表示扫描提前结束、上游截断或合并结果超过 20 条。
        return new ResponseData<>(new Results(hits.stream().sorted(order(term)).limit(20).toList(),truncated || hits.size()>20,partial));
    }
}

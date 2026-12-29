package com.coding.k8sserver.controllers.namespace;

import com.coding.common.models.k8s.dto.ResourceSearch.*;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.*;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import static com.coding.common.models.k8s.dto.ResourceSearch.order;

/** 资源检索的集群执行接口。 */
@Tag(name = "资源检索")
@RestController
@RequestMapping("/resource-lookup")
@RequiredArgsConstructor
public class ResourceLookupController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final KubernetesClientFactory clients;
    /** 声明本控制器采用 TENANT 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() { return AccessBoundary.TENANT; }

    /**
     * 按名称检索命名空间内的资源。
     *
     * @param q 查询条件
     * @return 统一响应，数据类型为 Results
     */
    @Operation(summary = "按名称检索命名空间内的资源")
    @PostMapping("/names")
    public ResponseData<Results> names(@RequestBody Query q) {
        String term = q.term();
        // 资源名检索也须先核实命名空间范围，再按访问模式选择客户端。
        ResourceAccessResolver.AccessContext scope =
                access.resolveNamespacedAccess(q.tenantId(), q.clusterId(), q.namespace());
        KubernetesClient client =
                scope.adminMode() ? clients.getAdminClient(q.clusterId()) : clients.getTenantClient(q.clusterId(), scope.tenantId());
        ListOptions limit = new ListOptionsBuilder().withLimit(250L).build();
        // 每种资源只读取第一页，任一类型仍有后续页时都要标记结果可能不完整。
        List<KubernetesResourceList<? extends HasMetadata>> pages = switch (q.kind()) {
            case "Pod" -> List.of(client.pods().inNamespace(q.namespace()).list(limit));
            case "Workload" -> List.of(client.apps().deployments().inNamespace(q.namespace()).list(limit),
                    client.apps().statefulSets().inNamespace(q.namespace()).list(limit),
                    client.apps().daemonSets().inNamespace(q.namespace()).list(limit));
            default -> throw new IllegalArgumentException("未知资源类型");
        };
        boolean truncated = false;
        List<Hit> hits = new ArrayList<>();
        for (KubernetesResourceList<? extends HasMetadata> page : pages) {
            truncated |= page.getMetadata().getContinue() != null && !page.getMetadata().getContinue().isEmpty();
            for (HasMetadata item : page.getItems()) {
                String name = item.getMetadata().getName();
                if (name.toLowerCase(Locale.ROOT).contains(term)) {
                    hits.add(new Hit(name,item.getKind(),q.namespace(),null));
                }
            }
        }
        return new ResponseData<>(new Results(hits.stream().sorted(order(term)).limit(20).toList(), truncated || hits.size()>20,false));
    }
}

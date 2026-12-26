package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.constants.ProbeNamespaces;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.health.ComponentDiagnostics;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/** 节点名与 Pod 归属只提供给平台管理侧，不扩展 UPSTREAM 工作负载探测的可见范围。 */
@Tag(name = "集群组件健康检查")
@RestController
@RequestMapping("/components/health")
public class ComponentHealthController implements AccessBoundaryAware {
    private final KubernetesClientFactory clients;
    private final ResourceAccessResolver access;
    private final List<String> namespaces;

    public ComponentHealthController(KubernetesClientFactory clients, ResourceAccessResolver access,
            @Value("${platform.k8s.probe-namespaces:" + ProbeNamespaces.DEFAULT_CSV + "}") List<String> namespaces) {
        this.clients = clients;
        this.access = access;
        this.namespaces = namespaces;
    }

    /** 声明本控制器采用 PLATFORM 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }

    // GPU Operator 来自管理员预检，不能把它的命名空间加入租户可访问的共享清单。
    private boolean allowed(ComponentHealth.Target t) {
        if (t == null || t.namespace() == null || t.name() == null
                || t.kind() == null || !Set.of("deployment", "daemonset", "statefulset").contains(t.kind())) {
            return false;
        }
        if (GpuOperatorPolicy.CODE.equals(t.namespace())) {
            if (!GpuOperatorPolicy.CODE.equals(t.code()) || "statefulset".equals(t.kind())) {
                return false;
            }
        } else if (!namespaces.contains(t.namespace())) {
            return false;
        }
        if ((t.ready() == null) != (t.desired() == null)) {
            return false;
        }
        // 仅实时查询接受前缀，不能把通配符用于按名字查询历史快照。
        if (t.ready() == null && t.name().endsWith("*")) {
            return t.name().matches("[a-z0-9][a-z0-9.-]{2,252}\\*");
        }
        return t.name().matches("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?");
    }

    /**
     * 批量读取组件工作负载就绪情况，诊断未就绪原因。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 ComponentHealth 列表
     */
    @PostMapping
    @Operation(summary = "批量读取组件工作负载就绪情况，诊断未就绪原因")
    public ResponseData<List<ComponentHealth>> diagnose(@RequestBody ComponentHealth.Query query) {
        access.assertClusterAccess(query.clusterId());
        if (query.targets() == null || query.targets().size() > 64
                || !query.targets().stream().allMatch(this::allowed)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "组件诊断目标无效或超出允许探测的范围");
        }
        // 同一请求复用命名空间内的工作负载快照，跨请求不共享诊断缓存。
        ComponentDiagnostics diagnostics = new ComponentDiagnostics(clients.getAdminClient(query.clusterId()));
        return new ResponseData<>(query.targets().stream().map(diagnostics::inspect).toList());
    }
}

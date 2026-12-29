package com.coding.k8sserver.controllers.base;

import com.coding.common.models.k8s.BaseResources;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 集群级资源的六个标准接口共用集群注册检查和管理客户端，不在此按租户过滤资源。
 *
 * <p>默认声明 {@link AccessBoundary#PLATFORM}，入口授权检查执行身份是否持有 {@code PLATFORM_SCOPE}。
 * 即使令牌包含平台角色，切入租户后也无法凭这些角色访问平台端点。
 * <p>子类若由上游限定租户可见范围，需显式声明 {@link AccessBoundary#UPSTREAM} 并说明依据。
 * 例如持久卷由 platform-api 的 {@code PersistentVolumeService} 核对有效分配和 PVC 双向绑定关系。
 */
public abstract class AbstractClusterResourceController<T extends BaseResources> implements AccessBoundaryAware {

    protected final KubernetesOperationsFactory operationsFactory;

    protected final ResourceAccessResolver accessResolver;

    protected AbstractClusterResourceController(KubernetesOperationsFactory operationsFactory,
                                                ResourceAccessResolver accessResolver) {
        this.operationsFactory = operationsFactory;
        this.accessResolver = accessResolver;
    }

    /**
     * 指定当前控制器管理的集群级资源。
     *
     * @return 操作工厂选择集群级资源实现时使用的资源类型
     */
    protected abstract ResourceType resourceType();

    /** 集群级资源默认要求平台身份。由上游核对归属的持久卷控制器会覆写此声明。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }

    /**
     * 列出集群级资源（body 传 clusterId/labelSelector）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 T 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出集群级资源（body 传 clusterId/labelSelector）")
    public ResponseData<List<T>> list(@RequestBody T body) {
        String clusterId = body.getClusterId();
        accessResolver.assertClusterAccess(clusterId);
        List<T> items = ops(clusterId).list(body.getLabelSelector(), body.getFieldSelector());
        items.forEach(item -> stamp(item, clusterId));
        return new ResponseData<>(items);
    }

    /**
     * 查询单个集群级资源。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 T
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询单个集群级资源")
    public ResponseData<T> get(@PathVariable String name,
                               @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        // 以请求指定且已登记的集群选择资源操作，查询结果再补回集群标识。
        T item = ops(clusterId).get(name);
        stamp(item, clusterId);
        return new ResponseData<>(item);
    }

    /**
     * 查询集群级资源 YAML（只读展示）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询集群级资源 YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        return new ResponseData<>(ops(clusterId).yaml(name));
    }

    /**
     * 创建集群级资源。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 T
     */
    @PostMapping
    @Operation(summary = "创建集群级资源")
    public ResponseData<T> create(@RequestParam String clusterId,
                                  @RequestBody T body) {
        accessResolver.assertClusterAccess(clusterId);
        // 创建使用已核对的请求参数选择集群，返回对象沿用该集群标识。
        T item = ops(clusterId).create(body);
        stamp(item, clusterId);
        return new ResponseData<>(item);
    }

    /**
     * 更新集群级资源。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 T
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新集群级资源")
    public ResponseData<T> update(@PathVariable String name,
                                  @RequestParam String clusterId,
                                  @RequestBody T body) {
        accessResolver.assertClusterAccess(clusterId);
        // 由请求参数选择集群，资源操作接收的是请求体，路径中的名称未单独传入。
        T item = ops(clusterId).update(body);
        stamp(item, clusterId);
        return new ResponseData<>(item);
    }

    /**
     * 删除集群级资源。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除集群级资源")
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        ops(clusterId).delete(name);
        return new ResponseData<>();
    }

    protected ClusterOperations<T> ops(String clusterId) {
        return operationsFactory.getClusterOperation(resourceType(), clusterId);
    }

    /**D5 回填：请求上下文回写 item，使返回对象可原样发回后续 update/delete */
    private void stamp(T item, String clusterId) {
        if (item != null) {
            item.setClusterId(clusterId);
        }
    }

}

package com.coding.k8sserver.controllers.base;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.BaseResources;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.system.ResponseData;
import com.coding.common.security.NamespaceOwnership;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ManagedResourceGuard;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.ResourceAccessResolver.AccessContext;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.List;

/**
 * 命名空间域资源 controller 统一基类：6 个标准端点（list/get/yaml/create/update/delete）
 * 与访问流程（身份解析 → 边界校验 → client 选择）只在此写一次。
 * <p>
 * 具体 controller 只提供 URL 前缀（{@code @RequestMapping}）与 {@link #resourceType()}；
 * 端点形态不一致的需求（如 Pod 日志流式）在子类中以新增方法扩展，create/update 可按产品语义覆写拒绝。
 * <p>
 * list 走 POST /list + body（clusterId/namespace/labelSelector），其余端点保持 query 参数形态。
 *
 * <h2>访问边界（{@link AccessBoundary}）</h2>
 * 本基类默认声明 {@link AccessBoundary#TENANT}：租户 token 的 tenantId 以 JWT claim 为唯一来源，
 * admin token（token 无 {@code tenantInfo}）必须显式传 tenantId 代操作；两者都要过分配表三元组
 * (tenantId, clusterId, namespace) 校验，并据此选 tenant client（最小权限，K8s RBAC 第二道闸）或 admin client。
 * <p>
 * 命名空间自身的约束资源覆写为 {@link AccessBoundary#PLATFORM}：
 * 它们由平台在「尚未分配给任何租户」的命名空间上创建，走租户边界会被分配表直接拒
 * （见 {@code ResourceQuotaController} / {@code LimitRangeController}）。
 * 该取值由 {@code BoundaryAuthorizationManager} 在请求期要求 {@code PLATFORM_SCOPE}，
 * 因此"免分配表校验"的路径不可能被租户触达 —— 不需要再靠挂载位置（前缀）来保证。
 */
public abstract class AbstractNamespacedResourceController<T extends BaseResources> implements AccessBoundaryAware {

    protected final KubernetesOperationsFactory operationsFactory;

    protected final ResourceAccessResolver accessResolver;

    /**
     * 资源保护（字段注入，避免改 24 个子类的构造器）。
     * <p>写入前用它拒绝受管资源；列表/详情回填 {@code managedBy} 供前端置灰。
     */
    @Autowired
    protected ManagedResourceGuard managedResourceGuard;

    protected AbstractNamespacedResourceController(KubernetesOperationsFactory operationsFactory,
                                                   ResourceAccessResolver accessResolver) {
        this.operationsFactory = operationsFactory;
        this.accessResolver = accessResolver;
    }

    /**
     * 指定当前控制器管理的命名空间级资源。
     *
     * @return 选择资源操作实现和校验客户端能力时使用的资源类型
     */
    protected abstract ResourceType resourceType();

    /**本资源适用的访问边界；默认租户边界（分配表三元组校验）。命名空间自身的约束资源覆写为 PLATFORM。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.TENANT;
    }

    /**
     * 跨全部命名空间列举（平台侧）。与 {@link #list} 的分工：
     * <ul>
     *   <li>{@code /list}：namespace 必填。租户调用方走分配表三元组，平台调用方代操作需显式 tenantId。</li>
     *   <li>{@code /list-all}：<b>不接受租户调用方</b>（{@code resolvePlatformNamespacedAccess} 里的平台侧身份
     *       校验会拒），也<b>不校验分配表</b> —— 它按定义就要覆盖"不属于任何租户的命名空间"（kube-system 等）。</li>
     * </ul>
     * 端点对<b>所有</b>命名空间级资源都存在，闸门只有两个，且都不在这里：
     * "本资源支不支持"由 {@link NamespacedOperations#listAll} 的实现决定（未实现 → OPERATION_NOT_SUPPORTED），
     * "要不要对外暴露"由 platform-api 的权限表决定（没配码就没有可达路径）。
     * <p>返回项各自带自己的 namespace（converter 从对象 metadata 取），<b>不</b>统一回填。
     */
    @PostMapping("/list-all")
    @Operation(summary = "跨全部命名空间列举（平台侧）")
    public ResponseData<List<T>> listAll(@RequestBody T body) {
        String clusterId = body.getClusterId();
        //平台侧身份校验在这里：租户 token 不持 PLATFORM_SCOPE → 直接拒（fail-closed）
        AccessContext ctx = accessResolver.resolvePlatformNamespacedAccess(clusterId);
        //adminMode=true ⇒ ops() 取的是 admin client（租户 SA 无集群范围 list 权限，只能用 admin）
        NamespacedOperations<T> adminOps = ops(ctx, clusterId);
        List<T> items = adminOps.listAll(body.getLabelSelector(), body.getFieldSelector());
        items.forEach(item -> {
            stampCluster(item, clusterId);
            stampManaged(item, clusterId, item.getNamespace());
        });
        return new ResponseData<>(items);
    }

    /**
     * 列出命名空间内资源（body 传 clusterId/namespace/labelSelector；租户模式 tenantId 以 JWT claim 为准）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 T 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出命名空间内资源（body 传 clusterId/namespace/labelSelector；租户模式 tenantId 以 JWT claim 为准）")
    public ResponseData<List<T>> list(@RequestBody T body) {
        String clusterId = body.getClusterId();
        String namespace = body.getNamespace();
        AccessContext ctx = resolve(body.getTenantId(), clusterId, namespace);
        List<T> items = ops(ctx, clusterId).list(namespace, body.getLabelSelector(), body.getFieldSelector());
        items.forEach(item -> {
            stamp(item, clusterId, namespace, ctx.tenantId());
            stampManaged(item, clusterId, namespace);
        });
        return new ResponseData<>(items);
    }

    /**
     * 查询单个资源。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 T
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询单个资源")
    public ResponseData<T> get(@PathVariable String name,
                               @RequestParam(required = false) String tenantId,
                               @RequestParam String clusterId,
                               @RequestParam String namespace) {
        AccessContext ctx = resolve(tenantId, clusterId, namespace);
        T item = ops(ctx, clusterId).get(namespace, name);
        stamp(item, clusterId, namespace, ctx.tenantId());
        stampManaged(item, clusterId, namespace);
        return new ResponseData<>(item);
    }

    /**
     * 查询资源 YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询资源 YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam(required = false) String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        AccessContext ctx = resolve(tenantId, clusterId, namespace);
        return new ResponseData<>(ops(ctx, clusterId).yaml(namespace, name));
    }

    /**
     * 创建资源（namespace 取 body）。
     *
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 T
     */
    @PostMapping
    @Operation(summary = "创建资源（namespace 取 body）")
    public ResponseData<T> create(@RequestParam(required = false) String tenantId,
                                  @RequestParam String clusterId,
                                  @RequestBody T body) {
        AccessContext ctx = resolveWrite(tenantId, clusterId, body);
        beforeCreate(body, clusterId);
        T item = ops(ctx, clusterId).create(body);
        stamp(item, clusterId, body.getNamespace(), ctx.tenantId());
        afterCreate(item, clusterId);
        return new ResponseData<>(item);
    }

    /**
     * 创建成功之后的钩子，默认什么都不做。
     *
     * <p>存在的理由：有资源在**创建成功那一刻**需要做一件只能在这一层做的事 ——
     * PipelineRun 要在此时开一条按需 watch（那条路径是 spec §4.1 指定的开 watch 时机）。
     * 子类覆写 {@code create} 会与基类的 {@code @PostMapping} 形成两个候选映射，
     * 所以给一个显式的钩子比让子类去覆写带注解的方法干净。
     */
    protected void afterCreate(T item, String clusterId) {
    }

    /**
     * 创建**之前**的钩子，默认什么都不做。
     *
     * <p>为什么是钩子而不是让子类覆写 {@code create}：{@link #afterCreate} 上面那条同理 ——
     * 覆写带注解的方法会形成两个候选映射。
     *
     * <p>用途：把**集群级事实**先补进请求体。那种读只能用 admin 凭据，而租户自管轨创建时
     * 用的是租户 SA（读了也是 Forbidden）—— 所以在入口问清楚，再交给 ops 用。
     */
    protected void beforeCreate(T body, String clusterId) {
    }

    protected void beforeUpdate(T body, String clusterId) {
    }

    /**
     * 更新资源（namespace 取 body）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 T
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新资源（namespace 取 body）")
    public ResponseData<T> update(@PathVariable String name,
                                  @RequestParam(required = false) String tenantId,
                                  @RequestParam String clusterId,
                                  @RequestBody T body) {
        AccessContext ctx = resolveWrite(tenantId, clusterId, body);
        // 挡住"路径是用户资源、body.name 是受管资源"的绕过：两者必须一致
        if (body.getName() != null && !body.getName().isBlank() && !body.getName().equals(name)) {
            throw new CloudPlatformException(
                    EnumResponseType.ERROR, "路径中的名称与请求体不一致");
        }
        assertNotManaged(ctx, clusterId, body.getNamespace(), name);
        beforeUpdate(body, clusterId);
        T item = ops(ctx, clusterId).update(body);
        stamp(item, clusterId, body.getNamespace(), ctx.tenantId());
        stampManaged(item, clusterId, body.getNamespace());
        return new ResponseData<>(item);
    }

    /**
     * 删除资源。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除资源")
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam(required = false) String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        AccessContext ctx = resolve(tenantId, clusterId, namespace);
        assertDeletable(ctx, clusterId, namespace, name);
        ops(ctx, clusterId).delete(namespace, name);
        return new ResponseData<>();
    }

    /**
     * 删除前的受管校验，默认与 {@link #update} 同口径（受管则拒）。
     *
     * <p>之所以单独成一个钩子而不是直接在 {@code delete} 里调 {@link #assertNotManaged}：
     * Pod 有意放行 —— 删 Pod 是"重启"，控制器会立刻重建，<b>不改变</b>工作负载的任何配置；
     * 而工作负载本身的编辑/伸缩/暂停/改镜像/回滚/删除仍由 update 与 WorkloadController 的
     * {@code assertNotManaged} 拦住。理由见 {@code PodController#assertDeletable}。
     */
    protected void assertDeletable(AccessContext ctx, String clusterId, String namespace, String name) {
        assertNotManaged(ctx, clusterId, namespace, name);
    }

    /**按 {@link #accessBoundary()} 选择解析入口：TENANT → 分配表边界；PLATFORM → 仅集群可达性 */
    private AccessContext resolveWrite(String tenantId, String clusterId, T body) {
        String supplied = body.getTenantId();
        if ((StringUtils.hasText(supplied) && StringUtils.hasText(tenantId)
                && !supplied.equals(tenantId)) || (StringUtils.hasText(body.getClusterId())
                && !clusterId.equals(body.getClusterId()))) {
            throw NamespaceOwnership.mismatch();
        }
        AccessContext ctx =
                resolve(StringUtils.hasText(tenantId) ? tenantId : supplied, clusterId, body.getNamespace());
        body.setTenantId(ctx.tenantId());
        body.setClusterId(clusterId);
        return ctx;
    }

    protected AccessContext resolve(String explicitTenantId, String clusterId, String namespace) {
        if (accessBoundary() == AccessBoundary.PLATFORM) {
            accessResolver.resolvePlatformNamespacedAccess(clusterId);
        }
        return accessResolver.resolveNamespacedAccess(explicitTenantId, clusterId, namespace);
    }

    /**租户模式→tenant client（最小权限）；admin 模式（含 PLATFORM 边界）→admin client */
    protected NamespacedOperations<T> ops(AccessContext ctx, String clusterId) {
        return ctx.adminMode()
                ? operationsFactory.getAdminNamespacedOperation(resourceType(), clusterId)
                : operationsFactory.getNamespacedOperation(resourceType(), clusterId, ctx.tenantId());
    }

    /**D5 回填：请求上下文回写 item，使列表/查询拿到的对象可原样发回后续 update/delete。
     *  PLATFORM 边界下 tenantId 为 null（无租户身份），等价于不回填。
     *  子类扩展的非标准端点（同一套身份解析）复用它，避免各写一遍三字段回填。 */
    /** 回填受管来源（前端据此置灰行内动作）。 */
    protected void stampManaged(T item, String clusterId, String namespace) {
        // 单测直接 new controller 时字段未注入（生产由 Spring 注入）；不注入时跳过回填
        if (item == null || managedResourceGuard == null) {
            return;
        }
        String ns = item.getNamespace() != null ? item.getNamespace() : namespace;
        item.setManagedBy(managedResourceGuard.managedBy(
                item.getLabels(), item.getAnnotations(), item.getOwnerReferences()));
    }

    /** 写入前的硬闸：读线上对象的标签/注解判受管，受管则抛 RESOURCE_MANAGED_BY_PLATFORM。 */
    protected void assertNotManaged(AccessContext ctx, String clusterId, String namespace, String name) {
        if (managedResourceGuard == null) {
            return;
        }
        T live = ops(ctx, clusterId).get(namespace, name);
        if (live == null) {
            return;   // 不存在时交给 ops 自己报 RESOURCE_NOT_EXIST
        }
        managedResourceGuard.assertMutable(live.getLabels(), live.getAnnotations(), live.getOwnerReferences());
    }

    protected void stamp(T item, String clusterId, String namespace, String tenantId) {
        if (item != null) {
            item.setClusterId(clusterId);
            item.setNamespace(namespace);
            item.setTenantId(tenantId);
        }
    }

    /**{@link #listAll} 专用回填：只回写 clusterId，<b>不碰</b> namespace —— 跨命名空间时每项 namespace 各不相同，
     *  必须保留 converter 从 metadata 取到的值（用 {@link #stamp} 会把它们全写成同一个）。 */
    private void stampCluster(T item, String clusterId) {
        if (item != null) {
            item.setClusterId(clusterId);
        }
    }
}

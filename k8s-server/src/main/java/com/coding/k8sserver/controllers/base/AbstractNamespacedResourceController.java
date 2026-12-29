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
 * 命名空间级资源的通用接口，统一解析身份、校验访问边界并选择 Kubernetes 客户端。
 * 子类指定路径和资源类型，可扩展资源专属操作以及创建、更新和删除前后的检查。
 *
 * <h2>访问边界（{@link AccessBoundary}）</h2>
 * 默认使用 {@link AccessBoundary#TENANT}。令牌已绑定租户时，按其租户、集群和命名空间核对分配，
 * 使用租户客户端。未绑定租户的平台身份使用管理端客户端，已分配空间还需核对实际归属和命名空间 UID。
 * <p>
 * {@link AccessBoundary#PLATFORM} 要求平台身份。单个命名空间操作仍核对目标空间归属，
 * 跨空间列表则只按平台身份和集群登记信息选择客户端。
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
     *   <li>{@code /list} 要求命名空间。平台身份可省略租户，显式指定时需与当前分配一致。</li>
     *   <li>{@code /list-all} 仅允许平台身份访问已登记集群，范围包含未分配给租户的命名空间。</li>
     * </ul>
     * 具体资源是否支持跨空间列举取决于 {@link NamespacedOperations#listAll} 的实现。
     * <p>返回项各自带自己的 namespace（converter 从对象 metadata 取），<b>不</b>统一回填。
     */
    @PostMapping("/list-all")
    @Operation(summary = "跨全部命名空间列举（平台侧）")
    public ResponseData<List<T>> listAll(@RequestBody T body) {
        String clusterId = body.getClusterId();
        // 跨空间列表不按单个分配记录过滤，先核对平台身份及集群登记。
        AccessContext ctx = accessResolver.resolvePlatformNamespacedAccess(clusterId);
        // 使用平台访问上下文选择管理端客户端。
        NamespacedOperations<T> adminOps = ops(ctx, clusterId);
        // 按两类选择器跨空间列举，每项保留资源自身的命名空间。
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
        // 按当前资源的访问边界核对身份和目标空间，后续读操作只使用解析出的上下文。
        AccessContext ctx = resolve(body.getTenantId(), clusterId, namespace);
        // 在单个空间内同时应用标签和字段选择器，租户路径使用租户凭据。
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
        // 先核对目标空间归属，平台访问时也不能用请求参数任意指定所属租户。
        AccessContext ctx = resolve(tenantId, clusterId, namespace);
        // 按访问模式选择客户端，读取范围限定在刚才核对过的空间内。
        T item = ops(ctx, clusterId).get(namespace, name);
        // 查询结果回填核实后的租户，平台访问未分配空间时该值可为空。
        stamp(item, clusterId, namespace, ctx.tenantId());
        // 依据返回对象本身的元数据识别受管来源，供详情页展示。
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
        // 核对请求体与请求参数中的集群和租户，先将确认的身份写回请求体。
        AccessContext ctx = resolveWrite(tenantId, clusterId, body);
        // 资源专属的创建前处理可以补齐集群信息，处理失败时不发起创建。
        beforeCreate(body, clusterId);
        // 沿用已核实的访问模式创建资源，租户模式使用租户服务账号。
        T item = ops(ctx, clusterId).create(body);
        // 在创建后的扩展处理前，先把集群、空间和实际租户写回返回对象。
        stamp(item, clusterId, body.getNamespace(), ctx.tenantId());
        // 将创建结果交给资源专属逻辑，例如流水线会用返回的空间和名称启动监听。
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
        // 先核实目标集群、租户和请求体指定的命名空间，后续检查与更新共用该上下文。
        AccessContext ctx = resolveWrite(tenantId, clusterId, body);
        // 挡住"路径是用户资源、body.name 是受管资源"的绕过：两者必须一致
        if (body.getName() != null && !body.getName().isBlank() && !body.getName().equals(name)) {
            throw new CloudPlatformException(
                    EnumResponseType.ERROR, "路径中的名称与请求体不一致");
        }
        // 从集群读取现有对象判断是否受管，不能仅凭请求体里的标签决定是否允许更新。
        assertNotManaged(ctx, clusterId, body.getNamespace(), name);
        // 通过受管检查后再执行资源专属的更新前处理。
        beforeUpdate(body, clusterId);
        // 更新沿用受管检查时的访问身份，避免用不同权限执行检查和写入。
        T item = ops(ctx, clusterId).update(body);
        // 更新结果使用已核实的租户信息，不直接沿用请求传入的租户标识。
        stamp(item, clusterId, body.getNamespace(), ctx.tenantId());
        // 根据更新结果重新判定受管来源，避免沿用请求中携带的旧标记。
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
        // 删除操作也要先解析租户与命名空间归属，再使用对应身份检查和执行。
        AccessContext ctx = resolve(tenantId, clusterId, namespace);
        // 默认禁止删除受管对象，允许子类为特定资源定义删除条件。
        assertDeletable(ctx, clusterId, namespace, name);
        // 删除沿用归属检查时确定的客户端类型和命名空间。
        ops(ctx, clusterId).delete(namespace, name);
        return new ResponseData<>();
    }

    /**
     * 删除前的受管校验，默认与 {@link #update} 同口径（受管则拒）。
     * Pod 控制器可单独放行删除。删除 Pod 不会直接修改其所属工作负载的模板，
     * 工作负载自身的变更仍需通过受管检查。
     */
    protected void assertDeletable(AccessContext ctx, String clusterId, String namespace, String name) {
        assertNotManaged(ctx, clusterId, namespace, name);
    }

    /** 核对请求参数与请求体中的集群和租户，按实际访问上下文回填写入目标。 */
    private AccessContext resolveWrite(String tenantId, String clusterId, T body) {
        String supplied = body.getTenantId();
        if ((StringUtils.hasText(supplied) && StringUtils.hasText(tenantId)
                && !supplied.equals(tenantId)) || (StringUtils.hasText(body.getClusterId())
                && !clusterId.equals(body.getClusterId()))) {
            throw NamespaceOwnership.mismatch();
        }
        // 优先采用请求参数中的租户，两处都未指定时由访问解析器按身份和分配记录确定。
        AccessContext ctx =
                resolve(StringUtils.hasText(tenantId) ? tenantId : supplied, clusterId, body.getNamespace());
        body.setTenantId(ctx.tenantId());
        body.setClusterId(clusterId);
        return ctx;
    }

    protected AccessContext resolve(String explicitTenantId, String clusterId, String namespace) {
        if (accessBoundary() == AccessBoundary.PLATFORM) {
            // 平台专属资源先限制调用身份，随后仍需核实单个命名空间的归属。
            accessResolver.resolvePlatformNamespacedAccess(clusterId);
        }
        return accessResolver.resolveNamespacedAccess(explicitTenantId, clusterId, namespace);
    }

    /**租户模式→tenant client（最小权限）；admin 模式（含 PLATFORM 边界）→admin client */
    protected NamespacedOperations<T> ops(AccessContext ctx, String clusterId) {
        // 平台代管时即使解析出了所属租户，仍由 adminMode 决定使用哪种凭据。
        return ctx.adminMode()
                ? operationsFactory.getAdminNamespacedOperation(resourceType(), clusterId)
                : operationsFactory.getNamespacedOperation(resourceType(), clusterId, ctx.tenantId());
    }

    /** 根据标签、注解和属主引用识别受管来源，供列表和详情展示。 */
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

    // 将已解析的目标信息写入返回对象，租户为空时也清除对象原有的租户值。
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

package com.coding.k8score.operations.workload;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.models.k8s.dto.WorkloadRevisionDTO;
import com.coding.k8score.converter.impl.workload.WorkloadConverter;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.apps.ControllerRevision;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 工作负载统一操作：Deployment / StatefulSet / DaemonSet 共用 WorkloadDTO（kind 区分）。
 * list 返回三种 kind 合并结果；get/delete/yaml 按名跨 kind 查找（deployment → statefulset → daemonset）。
 */
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class WorkloadOperations implements NamespacedOperations<WorkloadDTO> {

    public final static String apiVersion = "apps/v1";

    private final KubernetesClient client;

    private final WorkloadConverter converter;
    /** 工作负载操作前检查 Pod 规格的回调。 */
    @FunctionalInterface
    public interface PodGuard {
        /**
         * 在工作负载操作前校验 Pod 规格。
         *
         * @param client Kubernetes 客户端
         * @param namespace 命名空间
         * @param spec Pod 规格
         * @param scaleOnly 是否仅调整副本数
         */
        void enforce(KubernetesClient client, String namespace, PodSpec spec, boolean scaleOnly);
    }
    private final PodGuard podGuard;
    private final Consumer<PodSpec> validateScheduling;
    private final BiConsumer<HasMetadata, HasMetadata> validateUpdate;

    /**
     * 创建尚未配置 Pod、调度和更新检查的工作负载操作实例。
     * 需要这些检查的调用方须使用 {@code withPodGuard} 和 {@code withSchedulingGuards} 返回的实例。
     *
     * @param client 操作工作负载的集群客户端
     * @param converter 工作负载资源转换器
     */
    public WorkloadOperations(KubernetesClient client, WorkloadConverter converter) {
        this(client, converter, (c, ns, spec, scale) -> {}, spec -> {}, (old, next) -> {});
    }

    /** 写入、扩容和详情诊断复用同一只读调度校验。 */
    public WorkloadOperations withSchedulingGuards(Consumer<PodSpec> check) {
        return withSchedulingGuards(check, validateUpdate);
    }

    /** 为工作负载写入配置调度检查。 */
    public WorkloadOperations withSchedulingGuards(Consumer<PodSpec> check,
                                                    BiConsumer<HasMetadata, HasMetadata> onUpdate) {
        return new WorkloadOperations(client, converter, podGuard, check, onUpdate);
    }

    /** 设置 Pod 操作前的检查逻辑。 */
    public WorkloadOperations withPodGuard(PodGuard guard) {
        return new WorkloadOperations(client, converter, guard, validateScheduling, validateUpdate);
    }

    /** 完整表单会重建模板，行内改镜像和回滚直接使用各自的模板。 */
    private <T extends HasMetadata> T checkedFormUpdate(WorkloadDTO form, HasMetadata existing, T updated) {
        // 比对本次读取的线上模板，只保留未被修改且无法解析的固定 IP 注解。
        converter.preserveUnparsedIpAddrs(form.getPodTemplate(), templateOf(existing), templateOf(updated));
        // 用恢复注解后的最终对象执行 Pod、调度和更新校验。
        return checkedUpdate(existing, updated);
    }

    private <T extends HasMetadata> T checkedUpdate(HasMetadata existing, T updated) {
        // 对实际准备写入的模板执行 Pod 和调度检查，行内修改与回滚也会经过这里。
        enforceTemplate(updated);
        // 将变更前后的对象交给更新校验，供调用方评估滚动更新时的额外资源需求。
        validateUpdate.accept(existing, updated);
        return updated;
    }

    /** 创建和回滚均检查转换或替换后的最终模板。 */
    private <T extends HasMetadata> T enforceTemplate(T workload) {
        // 按最终对象的命名空间和 Pod 规格执行调用方设置的凭据与模板约束。
        podGuard.enforce(client, workload.getMetadata().getNamespace(), podSpecOf(workload), false);
        // 再按同一模板检查调度条件，任一检查失败都不会进入写入步骤。
        validateScheduling.accept(podSpecOf(workload));
        return workload;
    }

    /** 仅扩容可能新增副本。旧模板不合规时仍允许用户缩容或停机。 */
    private void checkScaleUp(HasMetadata live, Integer replicas, int requested) {
        if (requested > 0 && (replicas == null || requested > replicas)) {
            // 以扩容模式检查线上模板，副本数补丁不会把修改过的模板一并写回。
            podGuard.enforce(client, live.getMetadata().getNamespace(), podSpecOf(live), true);
            // 旧模板新增副本前仍需满足当前调度限制。
            validateScheduling.accept(podSpecOf(live));
        }
    }

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 按查询条件列出 Workload 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    @Override
    public List<WorkloadDTO> list(String namespace, String labelSelector, String fieldSelector) {
        String ns = StringUtils.hasText(namespace) ? namespace : "";
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }

        List<WorkloadDTO> result = new ArrayList<>();
        client.apps().deployments().inNamespace(ns).list(options).getItems()
                .forEach(d -> result.add(converter.revert(d)));
        client.apps().statefulSets().inNamespace(ns).list(options).getItems()
                .forEach(s -> result.add(converter.revert(s)));
        client.apps().daemonSets().inNamespace(ns).list(options).getItems()
                .forEach(ds -> result.add(converter.revert(ds)));
        return result;
    }

    /**
     * 跨全部命名空间列举（平台侧；本实例必须是 admin client，见 {@link NamespacedOperations#listAll}）。
     * <p>三族（Deployment / StatefulSet / DaemonSet）一次列全，合并成一个 List —— 与 {@link #list} 同形，
     * 只是把 inNamespace(ns) 换成 inAnyNamespace()。
     * <p>返回的每个 item 自带其所在 namespace —— converter 从 metadata 取，本方法<b>不做</b>统一回填。
     */
    @Override
    public List<WorkloadDTO> listAll(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<WorkloadDTO> result = new ArrayList<>();
        client.apps().deployments().inAnyNamespace().list(options).getItems()
                .forEach(d -> result.add(converter.revert(d)));
        client.apps().statefulSets().inAnyNamespace().list(options).getItems()
                .forEach(s -> result.add(converter.revert(s)));
        client.apps().daemonSets().inAnyNamespace().list(options).getItems()
                .forEach(ds -> result.add(converter.revert(ds)));
        return result;
    }

    /**
     * 按名称读取 Workload 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 查得的资源信息
     */
    @Override
    public WorkloadDTO get(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        Resolved resolved = resolve(namespace, name);
        WorkloadDTO result = toWorkloadDto(resolved);
        if (!(resolved.object() instanceof DaemonSet)) {
            try {
                validateScheduling.accept(podSpecOf(resolved.object()));
            } catch (CloudPlatformException denied) {
                result.setScaleUpBlockedReason(denied.getMessage());
            } catch (KubernetesClientException unavailable) {
                // 详情仍可读。真正扩容时必须重新校验，无法核实时由写入口拒绝。
                result.setScaleUpBlockedReason("暂时无法核对节点角色，请刷新或检查集群连接");
            }
        }
        return result;
    }

    /** 详情和回滚前的受管检查按相同口径提取线上对象的标签、注解和属主引用。 */
    private WorkloadDTO toWorkloadDto(Resolved resolved) {
        return switch (resolved.kind()) {
            case WorkloadConverter.KIND_DEPLOYMENT -> converter.revert((Deployment) resolved.object());
            case WorkloadConverter.KIND_STATEFULSET -> converter.revert((StatefulSet) resolved.object());
            default -> converter.revert((DaemonSet) resolved.object());
        };
    }

    /**
     * 创建 Workload 资源，通过 Server-Side Apply 提交变更。
     *
     * @return 创建操作的返回结果
     */
    @Override
    public WorkloadDTO create(WorkloadDTO workload) {
        String namespace = workload.getNamespace();
        String name = workload.getName();
        String kind = normalizeKind(workload.getKind());
        switch (kind) {
            case WorkloadConverter.KIND_DEPLOYMENT -> {
                if (client.apps().deployments().inNamespace(namespace).withName(name).get() != null) {
                    throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
                }
                // 先将请求转换为 Deployment，检查最终 Pod 模板后再以平台字段管理器提交。
                Deployment created = client.apps().deployments()
                        .inNamespace(namespace)
                        .resource(enforceTemplate(converter.convertDeployment(workload)))
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
                return converter.revert(created);
            }
            case WorkloadConverter.KIND_STATEFULSET -> {
                if (client.apps().statefulSets().inNamespace(namespace).withName(name).get() != null) {
                    throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
                }
                // 校验对象使用 StatefulSet 转换后的模板，检查通过后才连同卷申请等配置一起提交。
                StatefulSet created = client.apps().statefulSets()
                        .inNamespace(namespace)
                        .resource(enforceTemplate(converter.convertStatefulSet(workload)))
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
                return converter.revert(created);
            }
            default -> {
                if (client.apps().daemonSets().inNamespace(namespace).withName(name).get() != null) {
                    throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
                }
                // 按 DaemonSet 的实际 Pod 模板执行相同的写入前检查。
                DaemonSet created = client.apps().daemonSets()
                        .inNamespace(namespace)
                        .resource(enforceTemplate(converter.convertDaemonSet(workload)))
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
                return converter.revert(created);
            }
        }
    }

    /**
     * 更新工作负载：converter 重建完整 spec 后整体替换，保留不可变身份（name/namespace + spec.selector；
     * StatefulSet 另保留 serviceName）。DaemonSet 无副本概念，忽略 replicas。
     */
    @Override
    public WorkloadDTO update(WorkloadDTO workload) {
        String namespace = workload.getNamespace();
        String name = workload.getName();
        String kind = normalizeKind(workload.getKind());
        switch (kind) {
            case WorkloadConverter.KIND_DEPLOYMENT -> {
                Deployment existing = client.apps().deployments().inNamespace(namespace).withName(name).get();
                if (existing == null) {
                    throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
                }
                Deployment updated = converter.convertDeployment(workload);
                LabelSelector existingSelector = existing.getSpec() != null ? existing.getSpec().getSelector() : null;
                //selector 创建后不可变，沿用 existing 的 name/namespace/selector
                updated.getMetadata().setName(existing.getMetadata().getName());
                updated.getMetadata().setNamespace(existing.getMetadata().getNamespace());
                if (existingSelector != null) {
                    updated.getSpec().setSelector(existingSelector);
                }
                // 新旧 Deployment 一并交给更新校验，最终返回集群实际写入的对象。
                return converter.revert(client.apps().deployments().inNamespace(namespace)
                        .resource(checkedFormUpdate(workload, existing, updated))
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply());
            }
            case WorkloadConverter.KIND_STATEFULSET -> {
                StatefulSet existing = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
                if (existing == null) {
                    throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
                }
                StatefulSet updated = converter.convertStatefulSet(workload);
                LabelSelector existingSelector = existing.getSpec() != null ? existing.getSpec().getSelector() : null;
                //selector 创建后不可变，沿用 existing 的 name/namespace/selector
                updated.getMetadata().setName(existing.getMetadata().getName());
                updated.getMetadata().setNamespace(existing.getMetadata().getNamespace());
                if (existingSelector != null) {
                    updated.getSpec().setSelector(existingSelector);
                }
                //serviceName 不可变：existing 有则沿用，避免用户未改时被重置为 name
                if (existing.getSpec() != null && StringUtils.hasText(existing.getSpec().getServiceName())) {
                    updated.getSpec().setServiceName(existing.getSpec().getServiceName());
                }
                // 使用保留原选择器和服务名后的 StatefulSet 执行模板与更新检查。
                return converter.revert(client.apps().statefulSets().inNamespace(namespace)
                        .resource(checkedFormUpdate(workload, existing, updated))
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply());
            }
            default -> {
                DaemonSet existing = client.apps().daemonSets().inNamespace(namespace).withName(name).get();
                if (existing == null) {
                    throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
                }
                DaemonSet updated = converter.convertDaemonSet(workload);
                LabelSelector existingSelector = existing.getSpec() != null ? existing.getSpec().getSelector() : null;
                //沿用 existing 的 name/namespace/selector（DaemonSet selector 同样不可变）
                updated.getMetadata().setName(existing.getMetadata().getName());
                updated.getMetadata().setNamespace(existing.getMetadata().getNamespace());
                if (existingSelector != null) {
                    updated.getSpec().setSelector(existingSelector);
                }
                // 对沿用线上选择器的 DaemonSet 执行更新检查，提交后再转换为平台视图。
                return converter.revert(client.apps().daemonSets().inNamespace(namespace)
                        .resource(checkedFormUpdate(workload, existing, updated))
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply());
            }
        }
    }

    /** 校验与写入绑定到同类型对象、同一 resourceVersion。并发修改交给 API server 返回冲突。 */
    public WorkloadDTO scale(WorkloadDTO request, Consumer<WorkloadDTO> checkOwner) {
        Integer count = request.getReplicas();
        if (count == null || count < 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "副本数必须为非负整数");
        }
        String ns = request.getNamespace();
        String name = request.getName();
        PatchContext patchType = PatchContext.of(PatchType.JSON_MERGE);
        if (WorkloadConverter.KIND_DEPLOYMENT.equals(request.getKind())) {
            RollableScalableResource<Deployment> resource = client.apps().deployments().inNamespace(ns).withName(name);
            Deployment live = resource.get();
            if (live == null) {
                throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
            }
            // 归属检查使用刚读取的 Deployment，避免依赖请求中的受管标记。
            checkOwner.accept(converter.revert(live));
            // 将目标副本数与线上期望值比较，仅可能新增 Pod 时复查模板。
            checkScaleUp(live, live.getSpec() == null ? null : live.getSpec().getReplicas(), count);
            // 只提交副本数和本次读取的资源版本，避免改写 Pod 模板。
            return converter.revert(resource.patch(patchType, replicaPatch(live, count)));
        }
        if (WorkloadConverter.KIND_STATEFULSET.equals(request.getKind())) {
            RollableScalableResource<StatefulSet> resource =
                    client.apps().statefulSets().inNamespace(ns).withName(name);
            StatefulSet live = resource.get();
            if (live == null) {
                throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
            }
            // 先把线上 StatefulSet 转为平台视图，供调用方按实际归属判断是否允许伸缩。
            checkOwner.accept(converter.revert(live));
            // 是否需要重新校验模板取决于线上副本数和目标值，缩容仍可执行。
            checkScaleUp(live, live.getSpec() == null ? null : live.getSpec().getReplicas(), count);
            // 补丁沿用已核对的 StatefulSet 版本，提交冲突时不覆盖新版本。
            return converter.revert(resource.patch(patchType, replicaPatch(live, count)));
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "此类型不支持调节副本数");
    }

    private String replicaPatch(HasMetadata live, int count) {
        return Serialization.asJson(Map.of("metadata", Map.of("resourceVersion", live.getMetadata().getResourceVersion()),
                "spec", Map.of("replicas", count)));
    }
    /**
     * 删除指定的 Workload 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    @Override
    public void delete(String namespace, String name) {
        Resolved resolved = resolve(namespace, name);
        switch (resolved.kind()) {
            case WorkloadConverter.KIND_DEPLOYMENT ->
                    client.apps().deployments().inNamespace(namespace).withName(name).delete();
            case WorkloadConverter.KIND_STATEFULSET ->
                    client.apps().statefulSets().inNamespace(namespace).withName(name).delete();
            default ->
                    client.apps().daemonSets().inNamespace(namespace).withName(name).delete();
        }
    }

    // ==================== 列表页行内动作：改镜像 / 历史版本 / 回滚 ====================
    //
    // 查询历史只读集群对象。行内改镜像和回滚先取线上对象，再修改镜像或替换 Pod 模板。
    // 两种写操作都保留变更前的副本用于校验，无需从表单重新构造整份工作负载。

    /** Deployment 的版本注解（Deployment 自身与它名下的 ReplicaSet 都挂这个键） */
    static final String REVISION_ANNOTATION = "deployment.kubernetes.io/revision";
    /** 变更说明注解。平台<b>不写</b>它，只展示集群里已有的（kubectl --record / 其它工具写的） */
    static final String CHANGE_CAUSE_ANNOTATION = "kubernetes.io/change-cause";

    /**
     * 更新工作负载 Pod 模板中一个普通容器的镜像，提交前执行工作负载的更新校验。
     *
     * @param namespace 工作负载所在的命名空间
     * @param name 待更新的工作负载名称
     * @param containerName 要替换镜像的普通容器名称，不匹配初始化容器
     * @param image 写入目标容器的镜像引用
     * @throws CloudPlatformException 工作负载不存在，或没有该名字的容器
     */
    public WorkloadDTO updateImage(String namespace, String name, String containerName, String image) {
        Resolved resolved = resolve(namespace, name);
        // 先保留原始对象的副本，供镜像替换后的新旧模板比较使用。
        HasMetadata previous = Serialization.clone(resolved.object());
        PodSpec spec = podSpecOf(resolved.object());
        if (!setContainerImage(spec, containerName, image)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "工作负载「" + name + "」下没有名为「" + containerName + "」的容器"
                            + "（initContainers 的镜像请在编辑器里改）");
        }
        // 镜像修改走统一的模板和更新检查，保留线上对象其余配置。
        return applyAndRevert(resolved, previous);
    }

    /**
     * 把某个容器的镜像换成 {@code image}，返回是否命中。纯函数（供单测）：只碰 {@code image} 一个字段。
     */
    static boolean setContainerImage(PodSpec spec, String containerName, String image) {
        if (spec == null || spec.getContainers() == null) {
            return false;
        }
        for (Container c : spec.getContainers()) {
            if (containerName.equals(c.getName())) {
                c.setImage(image);
                return true;
            }
        }
        return false;
    }

    /**
     * 只返回列表中选定的工作负载实例的历史版本，按版本号从新到旧排列。
     *
     * @param namespace 已授权的命名空间
     * @param name 工作负载名称
     * @param kind 工作负载类型
     * @param uid 列表中该工作负载的 UID
     * @return 可唯一定位的历史版本
     * @throws CloudPlatformException 目标身份不完整、对象已删除或同名重建
     */
    public List<WorkloadRevisionDTO> revisions(String namespace, String name, String kind, String uid) {
        // 先按类型读取线上对象并核对 UID，不能把其他同名对象的历史展示给用户。
        Resolved resolved = resolveHistoryTarget(namespace, name, kind, uid);
        if (WorkloadConverter.KIND_DEPLOYMENT.equals(resolved.kind())) {
            // 当前版本取 Deployment 自身的注解，历史版本取所属 ReplicaSet 的注解。
            return deploymentRevisions(listReplicaSets(namespace), resolved.object());
        }
        // 仅比较当前控制器的历史模板和线上模板。
        return workloadRevisions(listControllerRevisions(namespace), resolved.object());
    }

    /**
     * 取指定版本的 Pod 模板覆盖当前工作负载，历史资源本身保持不变。
     *
     * @param namespace 已授权的命名空间
     * @param name 工作负载名称
     * @param kind 工作负载类型
     * @param uid 查询历史时选定的工作负载 UID
     * @param revision 目标版本号
     * @param assertMutable 用本次读取的线上对象检查是否允许修改
     * @return 集群写入后的工作负载
     * @throws CloudPlatformException 目标已变更、版本不可用或写入校验拒绝
     */
    public WorkloadDTO rollback(String namespace, String name, String kind, String uid, long revision,
                                Consumer<WorkloadDTO> assertMutable) {
        // 弹窗打开后对象可能已经重建，提交时必须重新核对列表中选定的 UID。
        Resolved resolved = resolveHistoryTarget(namespace, name, kind, uid);
        // 受管检查与写入使用同一次读取的对象，避免按名称重新查到另一种控制器。
        assertMutable.accept(toWorkloadDto(resolved));
        // 两类历史来源分别沿用列表的归属和重号筛选规则。
        PodTemplateSpec target = WorkloadConverter.KIND_DEPLOYMENT.equals(resolved.kind())
                ? deploymentRevisionTemplate(listReplicaSets(namespace), resolved.object(), revision)
                : controllerRevisionTemplate(listControllerRevisions(namespace), resolved.object(), revision);
        if (target == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST,
                    "工作负载「" + name + "」没有版本 " + revision + " 的可用历史记录"
                            + "（记录可能已被清理或版本号重复）");
        }
        // 替换模板前克隆当前对象，保留回滚前的副本数、更新策略和模板用于校验。
        HasMetadata previous = Serialization.clone(resolved.object());
        setTemplate(resolved.object(), target);
        // 回滚只改当前工作负载的模板，写入前仍执行本次请求配置的检查。
        return applyAndRevert(resolved, previous);
    }

    /** 历史和回滚只读取指定类型。旧 UID 不能用于同名新对象，缺少身份的请求也不回退到按名查找。 */
    private Resolved resolveHistoryTarget(String namespace, String name, String kind, String uid) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)
                || !StringUtils.hasText(kind) || !StringUtils.hasText(uid)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "请刷新工作负载列表后重新选择对象");
        }
        String type = kind.toLowerCase(Locale.ROOT);
        HasMetadata live = switch (type) {
            case WorkloadConverter.KIND_DEPLOYMENT ->
                    client.apps().deployments().inNamespace(namespace).withName(name).get();
            case WorkloadConverter.KIND_STATEFULSET ->
                    client.apps().statefulSets().inNamespace(namespace).withName(name).get();
            case WorkloadConverter.KIND_DAEMONSET ->
                    client.apps().daemonSets().inNamespace(namespace).withName(name).get();
            default -> throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "不支持的工作负载类型");
        };
        ObjectMeta meta = live == null ? null : live.getMetadata();
        if (meta == null || !uid.equals(meta.getUid()) || !type.equalsIgnoreCase(live.getKind())
                || !name.equals(meta.getName()) || !namespace.equals(meta.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST,
                    "工作负载已删除或重建，请刷新列表后重新选择");
        }
        meta.setManagedFields(null);
        return new Resolved(type, live);
    }

    /** 本命名空间全部 ReplicaSet（Deployment 版本历史用；归属过滤在纯函数里） */
    private List<ReplicaSet> listReplicaSets(String namespace) {
        return client.apps().replicaSets().inNamespace(namespace).list().getItems();
    }

    /** 本命名空间全部 ControllerRevision（STS/DS 版本历史用） */
    private List<ControllerRevision> listControllerRevisions(String namespace) {
        return client.apps().controllerRevisions().inNamespace(namespace).list().getItems();
    }

    /** 同一属主下每个版本号必须能唯一定位一条记录。重号不展示，也不根据集群返回顺序猜测模板。 */
    private static <T extends HasMetadata> Map<Long, T> uniqueRevisions(List<T> records, HasMetadata workload,
                                                                        Function<T, Long> revisionOf) {
        Map<Long, T> unique = new HashMap<>();
        Set<Long> duplicates = new HashSet<>();
        for (T record : records) {
            // 先排除其他控制器和旧实例，避免它们的版本号干扰当前对象的去重。
            if (!ownedBy(record, workload)) {
                continue;
            }
            // 无法解析的版本不进入候选。先记录所有重号，遍历结束后统一移除，避免第三条又被选中。
            Long revision = revisionOf.apply(record);
            if (revision == null) {
                continue;
            }
            T previous = unique.putIfAbsent(revision, record);
            if (previous != null) {
                duplicates.add(revision);
            }
        }
        duplicates.forEach(unique::remove);
        return unique;
    }

    /** 列表和回滚共用同一解析逻辑，版本注解缺失、格式非法或溢出时返回 null。 */
    private static Long replicaSetRevision(ReplicaSet rs) {
        // 仅解析 ReplicaSet 自身的版本注解，不能用 Deployment 的当前版本替代。
        return parseRevision(annotationOf(rs, REVISION_ANNOTATION));
    }

    /** Deployment 以自身注解判定当前版本，不能用最大历史版本号代替。 */
    static List<WorkloadRevisionDTO> deploymentRevisions(List<ReplicaSet> rsList, HasMetadata deployment) {
        String currentRevision = annotationOf(deployment, REVISION_ANNOTATION);
        // 先确定每个版本唯一所属的 ReplicaSet，再生成镜像摘要与变更说明。
        Map<Long, ReplicaSet> history = uniqueRevisions(rsList, deployment, WorkloadOperations::replicaSetRevision);
        NavigableMap<Long, WorkloadRevisionDTO> byRevision = new TreeMap<>();
        Map<Long, PodTemplateSpec> templates = new HashMap<>();
        history.forEach((rev, rs) -> {
            PodTemplateSpec tpl = templateOf(rs);
            templates.put(rev, tpl);
            byRevision.put(rev, revision(rev, rs.getMetadata().getName(), rs.getMetadata().getCreationTimestamp(),
                    annotationOf(rs, CHANGE_CAUSE_ANNOTATION), tpl, String.valueOf(rev).equals(currentRevision)));
        });
        return newestFirst(byRevision, templates);
    }

    /** 控制器历史允许省略补丁类型，显式声明的类型必须与属主一致。 */
    private static Map<Long, ControllerRevision> controllerHistory(List<ControllerRevision> revisions,
                                                                    HasMetadata workload) {
        // 先排除其他属主和重号记录，再核对模板，避免把同号的冲突记录误当成唯一记录。
        Map<Long, ControllerRevision> history = uniqueRevisions(revisions, workload, ControllerRevision::getRevision);
        history.values().removeIf(record -> {
            Object kind = switch (record.getData()) {
                case HasMetadata typed -> typed.getKind();
                case Map<?, ?> patch -> patch.get("kind");
                case null, default -> null;
            };
            return kind != null && !workload.getKind().equalsIgnoreCase(kind.toString());
        });
        return history;
    }

    /** StatefulSet 和 DaemonSet 用所属 ControllerRevision 的模板与线上模板比较，标记当前版本。 */
    static List<WorkloadRevisionDTO> workloadRevisions(List<ControllerRevision> revisions, HasMetadata workload) {
        PodTemplateSpec liveTemplate = templateOf(workload);
        // 两种控制器共用历史资源，只有目标实例的记录可以参与模板比较。
        Map<Long, ControllerRevision> history = controllerHistory(revisions, workload);
        NavigableMap<Long, WorkloadRevisionDTO> byRevision = new TreeMap<>();
        Map<Long, PodTemplateSpec> templates = new HashMap<>();
        history.forEach((rev, cr) -> {
            // 原始补丁可能没有类型信息，按已核对的线上控制器类型解析。
            PodTemplateSpec tpl = templateFromData(cr, workload.getKind());
            templates.put(rev, tpl);
            byRevision.put(rev, revision(rev, cr.getMetadata().getName(), cr.getMetadata().getCreationTimestamp(),
                    annotationOf(cr, CHANGE_CAUSE_ANNOTATION), tpl, tpl != null && tpl.equals(liveTemplate)));
        });
        return newestFirst(byRevision, templates);
    }

    /** 从当前 Deployment 的唯一目标版本提取模板副本，无可用记录时返回 null。 */
    static PodTemplateSpec deploymentRevisionTemplate(List<ReplicaSet> rsList, HasMetadata deployment, long revision) {
        // 与历史列表共用属主与版本筛选，跳过缺失或无法解析的版本注解。
        Map<Long, ReplicaSet> history = uniqueRevisions(rsList, deployment, WorkloadOperations::replicaSetRevision);
        // 复制目标模板并移除副本集专用的哈希标签，避免将控制器内部字段写回 Deployment。
        return withoutPodTemplateHash(templateOf(history.get(revision)));
    }

    /**
     * 剥掉 {@code pod-template-hash}：那是 Deployment 控制器写给 ReplicaSet 的内部标识，不属于 Deployment
     * 自己的 pod 模板 —— 带回去会污染用户在标签里看到的内容，而且它会被算进下一次 rollout 的模板哈希。
     * 返回副本，不动传进来的对象。
     */
    private static PodTemplateSpec withoutPodTemplateHash(PodTemplateSpec template) {
        if (template == null) {
            return null;
        }
        PodTemplateSpec copy = Serialization.clone(template);
        if (copy.getMetadata() != null && copy.getMetadata().getLabels() != null) {
            copy.getMetadata().getLabels().remove(POD_TEMPLATE_HASH_LABEL);
        }
        return copy;
    }

    /** Deployment 控制器打在 ReplicaSet pod 模板上的内部标签 */
    private static final String POD_TEMPLATE_HASH_LABEL = "pod-template-hash";

    /** StatefulSet 或 DaemonSet 的目标版本必须唯一，并且归当前工作负载所有。 */
    static PodTemplateSpec controllerRevisionTemplate(List<ControllerRevision> revisions, HasMetadata workload,
                                                      long revision) {
        Map<Long, ControllerRevision> history = controllerHistory(revisions, workload);
        ControllerRevision target = history.get(revision);
        // 只解析已核对属主和版本的目标，其他历史模板不参与写入。
        return target == null ? null : templateFromData(target, workload.getKind());
    }

    /**
     * 从 ControllerRevision 的 {@code .data} 里取 pod 模板。data 由 KubernetesDeserializer 反序列化，
     * 正常情况下已是类型化对象；若拿到的是 Map（不同 fabric8 版本 / 非内置控制器的 CR），退回 JSON 解一遍 ——
     * 这条兜底不做的话，某些集群上 STS/DS 回滚会静默报"版本不存在"。
     */
    private static PodTemplateSpec templateFromData(ControllerRevision cr, String kind) {
        Object data = cr.getData();
        if (data == null) {
            return null;
        }
        if (data instanceof StatefulSet sts) {
            return sts.getSpec() != null ? sts.getSpec().getTemplate() : null;
        }
        if (data instanceof DaemonSet ds) {
            return ds.getSpec() != null ? ds.getSpec().getTemplate() : null;
        }
        try {
            if (WorkloadConverter.KIND_DAEMONSET.equalsIgnoreCase(kind)) {
                DaemonSet ds = Serialization.unmarshal(Serialization.asJson(data), DaemonSet.class);
                return ds.getSpec() != null ? ds.getSpec().getTemplate() : null;
            }
            StatefulSet sts = Serialization.unmarshal(Serialization.asJson(data), StatefulSet.class);
            return sts.getSpec() != null ? sts.getSpec().getTemplate() : null;
        } catch (Exception e) {
            log.warn("ControllerRevision 数据解析失败，资源类型={}，异常类型={}",
                    kind, e.getClass().getSimpleName());
            return null;
        }
    }

    /** 仅接受同一命名空间、同一控制器实例的历史，UID 缺失时不能按同名对象处理。 */
    private static boolean ownedBy(HasMetadata record, HasMetadata workload) {
        ObjectMeta meta = record == null ? null : record.getMetadata();
        ObjectMeta owner = workload.getMetadata();
        if (meta == null || meta.getOwnerReferences() == null || owner == null
                || !StringUtils.hasText(owner.getUid()) || !Objects.equals(owner.getNamespace(), meta.getNamespace())) {
            return false;
        }
        for (OwnerReference ref : meta.getOwnerReferences()) {
            if (ref != null && Boolean.TRUE.equals(ref.getController())
                    && workload.getKind().equalsIgnoreCase(ref.getKind())
                    && owner.getName().equals(ref.getName()) && owner.getUid().equals(ref.getUid())) {
                return true;
            }
        }
        return false;
    }

    private static Long parseRevision(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            // 数值格式不合法时按缺失值处理，不把它当成零。
            return null;   // 注解被手工写坏时按"不是历史版本"处理，不让列表整体失败
        }
    }

    private static String annotationOf(HasMetadata obj, String key) {
        if (obj == null || obj.getMetadata() == null || obj.getMetadata().getAnnotations() == null) {
            return null;
        }
        return obj.getMetadata().getAnnotations().get(key);
    }

    private static WorkloadRevisionDTO revision(Long rev, String name, String createdAt, String changeCause,
                                                PodTemplateSpec template, boolean current) {
        WorkloadRevisionDTO dto = new WorkloadRevisionDTO();
        dto.setRevision(rev);
        dto.setName(name);
        dto.setCreatedAt(createdAt);
        dto.setChangeCause(changeCause);
        dto.setCurrent(current);
        List<String> images = new ArrayList<>();
        if (template != null && template.getSpec() != null && template.getSpec().getContainers() != null) {
            template.getSpec().getContainers().forEach(c -> images.add(c.getImage()));
        }
        dto.setImages(images);
        return dto;
    }

    // 只返回差异类别，不能把命令、脚本或环境变量的内容带到历史列表。
    private static List<WorkloadRevisionDTO> newestFirst(NavigableMap<Long, WorkloadRevisionDTO> byRevision,
                                                          Map<Long, PodTemplateSpec> templates) {
        byRevision.forEach((rev, item) -> {
            if (StringUtils.hasText(item.getChangeCause())) {
                return;
            }
            Long prior = byRevision.lowerKey(rev);
            if (prior == null) {
                return;
            }
            PodTemplateSpec a = templates.get(prior);
            PodTemplateSpec b = templates.get(rev);
            if (a == null || b == null || a.getSpec() == null || b.getSpec() == null) {
                return;
            }
            List<String> changes = new ArrayList<>();
            Map<String, Object> previous = containerFields(a, Container::getImage);
            Map<String, Object> current = containerFields(b, Container::getImage);
            if (!previous.keySet().equals(current.keySet())) {
                item.setChangeCause("相比 #" + prior + " 变更了容器列表");
                return;
            }
            if (!previous.equals(current)) {
                changes.add("镜像");
            }
            if (!containerFields(a, Container::getCommand).equals(containerFields(b, Container::getCommand))) {
                changes.add("启动命令");
            }
            if (!containerFields(a, Container::getArgs).equals(containerFields(b, Container::getArgs))) {
                changes.add("启动参数");
            }
            if (!containerFields(a, Container::getResources).equals(containerFields(b, Container::getResources))) {
                changes.add("资源配置");
            }
            if (!changes.isEmpty()) {
                item.setChangeCause("相比 #" + prior + " 变更了" + String.join("、", changes));
            }
        });
        return new ArrayList<>(byRevision.descendingMap().values());
    }

    private static Map<String, Object> containerFields(PodTemplateSpec template,
                                                        Function<Container, ?> read) {
        Map<String, Object> result = new HashMap<>();
        PodSpec spec = template.getSpec();
        if (spec.getInitContainers() != null) {
            spec.getInitContainers().forEach(c -> result.put("init/" + c.getName(), read.apply(c)));
        }
        if (spec.getContainers() != null) {
            spec.getContainers().forEach(c -> result.put(c.getName(), read.apply(c)));
        }
        return result;
    }

    /** pod 模板：工作负载三种 kind 与 ReplicaSet 都有 {@code spec.template}（RS 的模板 = 那一版的历史内容） */
    private static PodTemplateSpec templateOf(Object obj) {
        return switch (obj) {
            case Deployment d -> d.getSpec() != null ? d.getSpec().getTemplate() : null;
            case StatefulSet s -> s.getSpec() != null ? s.getSpec().getTemplate() : null;
            case DaemonSet ds -> ds.getSpec() != null ? ds.getSpec().getTemplate() : null;
            case ReplicaSet rs -> rs.getSpec() != null ? rs.getSpec().getTemplate() : null;
            case null, default -> null;
        };
    }

    private static PodSpec podSpecOf(Object workload) {
        PodTemplateSpec tpl = templateOf(workload);
        return tpl != null ? tpl.getSpec() : null;
    }

    private static void setTemplate(Object workload, PodTemplateSpec template) {
        PodTemplateSpec copy = Serialization.clone(template);
        if (workload instanceof Deployment d) {
            d.getSpec().setTemplate(copy);
        } else if (workload instanceof StatefulSet s) {
            s.getSpec().setTemplate(copy);
        } else {
            ((DaemonSet) workload).getSpec().setTemplate(copy);
        }
    }

    /**
     * 把"读回来改过的线上对象"按 SSA 写回（与 update() 同一个 fieldManager 身份）。
     * <p>为什么整体提交而不是只 patch 改动的字段：SSA 的语义是"提交的 apply config 就是我的全部声明"，
     * 同一个 fieldManager 提交**局部**对象会把它原本拥有的其它字段删掉。起点既然是线上对象，
     * 整体提交与线上值的差异就只有我们改的那一处。
     * <p>status 属于服务端/其它控制器，清掉再提交（避免把读到的旧状态当成我们的声明写回去）。
     */
    private WorkloadDTO applyAndRevert(Resolved resolved, HasMetadata previous) {
        // 以变更前的副本和修改后的线上对象执行检查，通过后才清除服务端维护的元数据。
        checkedUpdate(previous, resolved.object());
        ObjectMeta meta = metaOf(resolved.object());
        meta.setManagedFields(null);
        // resourceVersion/generation 是服务端与其它控制器的字段：带上 resourceVersion 会让这次 SSA 变成
        // 乐观锁（Deployment 控制器只要刷一次 status 就变了版本号 → 我们的写入平白失败）。
        meta.setResourceVersion(null);
        meta.setGeneration(null);
        switch (resolved.kind()) {
            case WorkloadConverter.KIND_DEPLOYMENT -> {
                Deployment d = (Deployment) resolved.object();
                d.setStatus(null);
                return converter.revert(client.apps().deployments()
                        .inNamespace(meta.getNamespace()).resource(d)
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply());
            }
            case WorkloadConverter.KIND_STATEFULSET -> {
                StatefulSet s = (StatefulSet) resolved.object();
                s.setStatus(null);
                return converter.revert(client.apps().statefulSets()
                        .inNamespace(meta.getNamespace()).resource(s)
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply());
            }
            default -> {
                DaemonSet ds = (DaemonSet) resolved.object();
                ds.setStatus(null);
                return converter.revert(client.apps().daemonSets()
                        .inNamespace(meta.getNamespace()).resource(ds)
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply());
            }
        }
    }

    private static ObjectMeta metaOf(Object workload) {
        if (workload instanceof Deployment d) {
            return d.getMetadata();
        }
        if (workload instanceof StatefulSet s) {
            return s.getMetadata();
        }
        return ((DaemonSet) workload).getMetadata();
    }

    /**
     * 导出 YAML 格式的 Workload 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        Resolved resolve = resolve(namespace, name);


        return Serialization.asYaml(resolve(namespace, name).object());
    }

    /**按名跨 kind 查找：deployment → statefulset → daemonset */
    private Resolved resolve(String namespace, String name) {
        Deployment d = client.apps().deployments().inNamespace(namespace).withName(name).get();
        if (d != null) {
            if ( d.getMetadata() != null) {
                d.getMetadata().setManagedFields(null);
            }
            return new Resolved(WorkloadConverter.KIND_DEPLOYMENT, d);
        }
        StatefulSet s = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
        if (s != null) {
            if ( s.getMetadata() != null) {
                s.getMetadata().setManagedFields(null);
            }
            return new Resolved(WorkloadConverter.KIND_STATEFULSET, s);
        }
        DaemonSet ds = client.apps().daemonSets().inNamespace(namespace).withName(name).get();
        if (ds != null) {
            if ( ds.getMetadata() != null) {
                ds.getMetadata().setManagedFields(null);
            }
            return new Resolved(WorkloadConverter.KIND_DAEMONSET, ds);
        }
        throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
    }

    private String normalizeKind(String kind) {
        if (!StringUtils.hasText(kind)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "工作负载 kind 不能为空（deployment/statefulset/daemonset）");
        }
        String k = kind.trim().toLowerCase();
        if (k.equals(WorkloadConverter.KIND_DEPLOYMENT)
                || k.equals(WorkloadConverter.KIND_STATEFULSET)
                || k.equals(WorkloadConverter.KIND_DAEMONSET)) {
            return k;
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "不支持的工作负载类型: " + kind);
    }

    /**
     * kind + 原始 K8s 对象
     *
     * @param kind 解析出的工作负载类型
     * @param object 对应的资源对象
     */
    private record Resolved(String kind, HasMetadata object) {
    }

}

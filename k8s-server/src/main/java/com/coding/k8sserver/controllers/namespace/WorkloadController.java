package com.coding.k8sserver.controllers.namespace;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.FailureDiagnostics;
import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.k8sserver.services.BusinessCredentials;
import com.coding.k8sserver.services.BusinessPodPolicy;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import org.springframework.web.bind.annotation.PutMapping;
import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.models.k8s.dto.GpuSchedulingPreview;
import com.coding.common.models.k8s.dto.GpuWorkloadOptions;
import com.coding.common.models.k8s.dto.PodTemplateDTO;
import com.coding.k8sserver.services.WorkloadGpuService;
import com.coding.common.models.k8s.dto.WorkloadRevisionDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.workload.WorkloadOperations;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.components.ResourceAccessResolver.AccessContext;
import com.coding.k8sserver.controllers.base.AbstractNamespacedResourceController;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Objects;

/**
 * 命名空间域 - 工作负载统一管理（Deployment/StatefulSet/DaemonSet，kind 在 DTO 内区分）。
 * list 返回三种 kind 合并结果；get/delete/yaml 按名跨 kind 查找（k8s-core 侧实现）。
 *
 * <h2>本类的三个扩展端点（非六端点形态）</h2>
 * 列表页的行内动作，都在 {@link com.coding.k8score.operations.workload.WorkloadOperations} 里实现：
 * <ul>
 *   <li>{@code POST /{name}/image}     改一个容器的镜像（直接发版）</li>
 *   <li>{@code GET  /{name}/revisions} 历史版本列表（Deployment→ReplicaSet；STS/DS→ControllerRevision）</li>
 *   <li>{@code POST /{name}/rollback}  回滚到指定版本（只写工作负载本身）</li>
 * </ul>
 * 三者都沿用本 controller 的 TENANT 边界与 tenant/admin client 选择（租户 SA 的 apps 组权限覆盖
 * deployments/replicasets/statefulsets/daemonsets；<b>ControllerRevision 需要模板里有 controllerrevisions</b>，
 * 见 V2026_10_11_1 迁移）。本层按操作目标集群校验访问边界和 Pod 调度策略。
 */
@Tag(name = "资源管理-工作负载", description = "命名空间内工作负载 Deployment/StatefulSet/DaemonSet（双模访问，边界=分配表）")
@RestController
@RequestMapping("/workloads")
public class WorkloadController extends AbstractNamespacedResourceController<WorkloadDTO> {

    private final BusinessCredentials credentials;
    private final WorkloadGpuService gpu;
    private final TenantSchedulingGuard scheduling;

    public WorkloadController(KubernetesOperationsFactory operationsFactory, ResourceAccessResolver accessResolver,
                              WorkloadGpuService gpu, TenantSchedulingGuard scheduling, BusinessCredentials credentials) {
        super(operationsFactory, accessResolver);
        this.credentials = credentials;
        this.gpu = gpu;
        this.scheduling = scheduling;
    }

    /** 基类的创建、更新与行内操作统一使用请求中已授权的集群，不能采信 body 自带的 clusterId。 */
    @Override
    protected WorkloadOperations ops(AccessContext ctx, String clusterId) {
        return operationsFactory.getWorkloadOperation(clusterId, ctx.tenantId(), ctx.adminMode())
                .withPodGuard((client, ns, spec, scale) -> {
                    if (scale && !Boolean.FALSE.equals(spec.getAutomountServiceAccountToken())) {
                        throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE,
                                "旧模板未关闭 ServiceAccount 令牌挂载，请先检查并重新保存工作负载再扩容");
                    }
                    // 按本次访问模式建立凭据检查范围，平台代管时不将空间所属租户当作调用身份。
                    BusinessPodPolicy.enforce(spec, ns, client, credentials.namespaceScope(clusterId, ctx.adminMode() ? null : ctx.tenantId()));
                })
                .withSchedulingGuards(spec -> scheduling.enforce(clusterId, spec),
                        (old, next) -> checkGpu(() -> gpu.validateUpdate(clusterId, old, next)));
    }

    /**
     * 查询工作负载可用的 GPU 规格。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 GpuWorkloadOptions
     */
    @Operation(summary = "查询工作负载可用的 GPU 规格")
    @PostMapping("/gpu-options")
    public ResponseData<GpuWorkloadOptions> gpuOptions(@RequestBody WorkloadDTO body) {
        resolve(body.getTenantId(),body.getClusterId(),body.getNamespace());
        return new ResponseData<>(gpu.options(body.getClusterId(),body.getNamespace()));
    }

    /**
     * 预览工作负载 GPU 调度结果。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 GpuSchedulingPreview
     */
    @Operation(summary = "预览工作负载 GPU 调度结果")
    @PostMapping("/gpu-preview")
    public ResponseData<GpuSchedulingPreview> gpuPreview(@RequestBody WorkloadDTO body) {
        resolve(body.getTenantId(),body.getClusterId(),body.getNamespace());
        try {
            return new ResponseData<>(gpu.preview(body));
        } catch (BusinessValidationException invalid) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, invalid.getMessage());
        } catch (IllegalArgumentException technical) {
            throw FailureDiagnostics.technical(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                    "GPU 调度预览失败，请核对资源配置", technical);
        }
    }

    @Override protected void beforeCreate(WorkloadDTO body, String clusterId) {
        checkGpu(() -> gpu.validate(body, clusterId));
    }

    private static void checkGpu(Runnable check) {
        try {
            check.run();
        } catch (BusinessValidationException invalid) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, invalid.getMessage());
        } catch (IllegalArgumentException technical) {
            throw FailureDiagnostics.technical(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                    "GPU 资源校验失败，请核对工作负载配置", technical);
        }
    }

    @Override
    protected ResourceType resourceType() {
        return ResourceType.WORKLOAD;
    }

    /**
     * 更新工作负载配置或仅调整副本数。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @Operation(summary = "更新工作负载配置或仅调整副本数", description = "replicasOnly 为 true 时仅调整副本数。")
    @Override
    @PutMapping("/{name}")
    public ResponseData<WorkloadDTO> update(@PathVariable String name, @RequestParam(required = false) String tenantId,
                                            @RequestParam String clusterId, @RequestBody WorkloadDTO body) {
        if (!Boolean.TRUE.equals(body.getReplicasOnly())) {
            return super.update(name, tenantId, clusterId, body);
        }
        if (!name.equals(body.getName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "工作负载名称不一致");
        }
        AccessContext ctx = resolve(tenantId, clusterId, body.getNamespace());
        WorkloadDTO result = ops(ctx, clusterId)
                .scale(body, live -> {
                    managedResourceGuard.assertMutable(live.getLabels(), live.getAnnotations(), live.getOwnerReferences());
                    if (live.getOwnerReferences() != null && !live.getOwnerReferences().isEmpty()) {
                        throw new CloudPlatformException(EnumResponseType.ERROR, "请通过所属控制器调整副本数");
                    }
                    if (body.getReplicas() != null && body.getReplicas() > Objects.requireNonNullElse(live.getReplicas(), 1)) {
                        live.setReplicas(body.getReplicas());
                        checkGpu(() -> gpu.validate(live, clusterId));
                    }
                    PodTemplateDTO template = live.getPodTemplate();
                    if (template != null && template.getStaticIps() != null && !template.getStaticIps().isEmpty()
                            && !Integer.valueOf(1).equals(body.getReplicas())) {
                        throw new CloudPlatformException(EnumResponseType.ERROR, "固定 IP 工作负载仅支持单副本");
                    }
                });
        stamp(result, clusterId, body.getNamespace(), ctx.tenantId());
        return new ResponseData<>(result);
    }
    /**
     * 改一个容器的镜像（直接发版）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping("/{name}/image")
    @Operation(summary = "改一个容器的镜像（直接发版）",
            description = "只改该容器的 image：读回线上对象 → 改 → SSA 写回，未建模字段不丢；触发一次滚动更新")
    public ResponseData<WorkloadDTO> updateImage(@PathVariable String name,
                                                @RequestParam(required = false) String tenantId,
                                                @RequestParam String clusterId,
                                                @RequestBody ImageRequest body) {
        AccessContext ctx = resolve(tenantId, clusterId, body.getNamespace());
        assertNotManaged(ctx, clusterId, body.getNamespace(), name);
        WorkloadDTO item = ops(ctx, clusterId)
                .updateImage(body.getNamespace(), name, body.getContainerName(), body.getImage());
        stamp(item, clusterId, body.getNamespace(), ctx.tenantId());
        return new ResponseData<>(item);
    }

    /**
     * 历史版本列表（新→旧）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @param kind 列表中选定的工作负载类型
     * @param uid 列表中选定的工作负载 UID
     * @return 封装在统一响应中的 WorkloadRevisionDTO 列表
     */
    @GetMapping("/{name}/revisions")
    @Operation(summary = "历史版本列表（新→旧）", description = "按工作负载类型和 UID 查询所属 ReplicaSet 或 ControllerRevision，排除重复版本号")
    public ResponseData<List<WorkloadRevisionDTO>> revisions(
            @PathVariable String name, @RequestParam(required = false) String tenantId,
            @RequestParam String clusterId, @RequestParam String namespace,
            @Parameter(description = "工作负载类型，deployment、statefulset 或 daemonset") @RequestParam String kind,
            @Parameter(description = "工作负载列表返回的对象 UID") @RequestParam String uid) {
        AccessContext ctx = resolve(tenantId, clusterId, namespace);
        // 使用当前租户或平台身份的集群客户端，按选定实例查询历史。
        return new ResponseData<>(ops(ctx, clusterId).revisions(namespace, name, kind, uid));
    }

    /**
     * 回滚到指定版本。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 WorkloadDTO
     */
    @PostMapping("/{name}/rollback")
    @Operation(summary = "回滚到指定版本",
            description = "核对所选工作负载的类型和 UID，通过受管检查后使用唯一匹配的历史 Pod 模板触发滚动更新。")
    public ResponseData<WorkloadDTO> rollback(@PathVariable String name,
                                              @RequestParam(required = false) String tenantId,
                                              @RequestParam String clusterId,
                                              @RequestBody RollbackRequest body) {
        AccessContext ctx = resolve(tenantId, clusterId, body.getNamespace());
        if (body.getRevision() == null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "必须指定要回滚到的版本号");
        }
        // 由执行层把按类型和 UID 核对过的对象交给原有受管检查，拒绝后不读取历史或执行写入。
        WorkloadDTO item = ops(ctx, clusterId).rollback(body.getNamespace(), name, body.getKind(), body.getUid(),
                body.getRevision(), live -> managedResourceGuard.assertMutable(
                        live.getLabels(), live.getAnnotations(), live.getOwnerReferences()));
        stamp(item, clusterId, body.getNamespace(), ctx.tenantId());
        return new ResponseData<>(item);
    }

    /** 改镜像请求体（局部 DTO，不入库） */
    @Schema(description = "工作负载容器镜像更新请求")
    public static class ImageRequest {
        @Schema(description = "命名空间名称")
        private String namespace;
        @Schema(description = "容器名称")
        private String containerName;
        @Schema(description = "镜像引用")
        private String image;

        public String getNamespace() { return namespace; }
        public void setNamespace(String namespace) { this.namespace = namespace; }
        public String getContainerName() { return containerName; }
        public void setContainerName(String containerName) { this.containerName = containerName; }
        public String getImage() { return image; }
        public void setImage(String image) { this.image = image; }
    }

    /** 回滚请求体（局部 DTO，不入库） */
    @Schema(description = "工作负载版本回滚请求")
    public static class RollbackRequest {
        @Schema(description = "命名空间名称", requiredMode = Schema.RequiredMode.REQUIRED)
        private String namespace;
        @Schema(description = "与查询历史时一致的工作负载类型，deployment、statefulset 或 daemonset",
                requiredMode = Schema.RequiredMode.REQUIRED)
        private String kind;

        @Schema(description = "查询历史时选定的工作负载 UID，同名重建后需要重新选择", requiredMode = Schema.RequiredMode.REQUIRED)
        private String uid;
        @Schema(description = "回滚目标修订号", requiredMode = Schema.RequiredMode.REQUIRED)
        private Long revision;

        public String getNamespace() { return namespace; }
        public void setNamespace(String namespace) { this.namespace = namespace; }
        public String getKind() { return kind; }
        public void setKind(String kind) { this.kind = kind; }
        public String getUid() { return uid; }
        public void setUid(String uid) { this.uid = uid; }
        public Long getRevision() { return revision; }
        public void setRevision(Long revision) { this.revision = revision; }
    }
}

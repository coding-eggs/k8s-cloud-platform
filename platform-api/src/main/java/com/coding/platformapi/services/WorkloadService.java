package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ObjectDiagnostics;
import com.coding.common.models.k8s.dto.PvcTemplateDTO;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.ServiceType;
import com.coding.common.models.k8s.dto.ContainerDTO;
import com.coding.common.models.k8s.dto.EmptyDirVolumeDTO;
import com.coding.common.models.k8s.dto.EnvDTO;
import com.coding.common.models.k8s.dto.ImagePullSecretRefDTO;
import com.coding.common.models.k8s.dto.PodDTO;
import com.coding.common.models.k8s.dto.PodSpecDTO;
import com.coding.common.models.k8s.dto.PodTemplateDTO;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.common.models.k8s.dto.ServicePortDTO;
import com.coding.common.models.k8s.dto.VolumeDTO;
import com.coding.common.models.k8s.dto.VolumeMountDTO;
import com.coding.common.models.k8s.dto.WaypointRefDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.models.k8s.dto.WorkloadRevisionDTO;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sWorkloadClient;
import com.coding.platformapi.models.WorkloadImageRequest;
import com.coding.platformapi.models.WorkloadMeshToggleRequest;
import com.coding.platformapi.models.WorkloadObservabilityRequest;
import com.coding.platformapi.app.OtelInjection;
import com.coding.platformapi.models.WorkloadRollbackRequest;
import com.coding.platformapi.services.validation.WorkloadValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 工作负载业务层：create/update 先跑 §5 硬约束，通过再透传 k8s-server；list/get 额外 join 同命名空间 Service，算出对外暴露端口。
 *  分层约定见 docs/development/backend-layering.md。
 *
 * <p>{@link #meshToggle} 引用 {@link GatewayService} 只为校验 waypoint 名是否存在（B3 §11），
 * 归属仍是"工作负载域"：Gateway 侧只借一个只读候选查询，不产生跨资源的写编排。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkloadService {

    /** 与 k8s-core CoreV1NamespaceConverter.LABEL_DATAPLANE_MODE / LABEL_USE_WAYPOINT 同值
     *  （platform-api 不依赖 k8s-core，故本地重复声明，改一处需同步） */
    static final String LABEL_DATAPLANE_MODE = "istio.io/dataplane-mode";
    static final String LABEL_USE_WAYPOINT = "istio.io/use-waypoint";
    /** use-waypoint 的"显式不使用"取值（关掉命名空间级 waypoint 的继承） */
    private static final String USE_WAYPOINT_NONE = "none";
    /** ztunnel 认的两个 ambient 取值：ambient 纳入、none 排除 */
    private static final List<String> DATAPLANE_MODES = List.of("ambient", "none");

    // ==================== OTel 可观测接入（批次一） ====================

    // 常量与计算都在 OtelInjection（与应用服务的 desired.otel 共用），这里只做别名，保持下方读线上对象的代码不变
    private static final String OTEL_INJECT_PREFIX = OtelInjection.INJECT_PREFIX;
    private static final Map<String, String> OTEL_INJECT_KEYS = OtelInjection.INJECT_KEYS;
    private static final String OTEL_SERVICE_NAME_ENV = OtelInjection.SERVICE_NAME_ENV;
    private static final String OTEL_TRACES_SAMPLER_ENV = OtelInjection.SAMPLER_ENV;
    private static final String OTEL_TRACES_SAMPLER_ARG_ENV = OtelInjection.SAMPLER_ARG_ENV;
    private static final String OTEL_SIDECAR_ANNOTATION = OtelInjection.SIDECAR_ANNOTATION;
    private static final String OTEL_SIDECAR_VALUE = OtelInjection.SIDECAR_VALUE;
    private static final String OTEL_LOG_VOLUME = OtelInjection.LOG_VOLUME;
    private static final String OTEL_LOG_FILE_ANNOTATION = OtelInjection.LOG_FILE_ANNOTATION;

    /** 读取当前对象的创建、调度和运行事件。 */
    public ObjectDiagnostics diagnostics(ObjectDiagnostics.Query query) {
        if (!Set.of("deployment", "statefulset", "daemonset", "job", "cronjob")
                .contains(query.kind().toLowerCase(Locale.ROOT))) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, "不支持的工作负载类型");
        }
        return workloadClient.diagnostics(query);
    }

    private final K8sClient k8s;
    private final K8sWorkloadClient workloadClient;
    private final WorkloadValidator validator;
    private final GatewayService gatewayService;
    /** 依赖组件的开关（ambient / OTel）只在「从关到开」时过这道门禁，关闭与无关编辑放行 */
    private final ComponentFeatureGuard featureGuard;
    private final StorageClassService storageClasses;

    // ==================== 列表页行内动作（改镜像 / 历史版本 / 回滚）====================
    //
    // 三个动作的 K8s 语义都在 k8s-core（改一个字段 / 归一版本 / 覆盖 pod 模板），本层只做请求形态校验。
    // 容器是否真的存在由 k8s-server 侧判（它读的是线上对象，才是权威）—— 同一规则不在两处各写一份。

    /**
     * 改一个容器的镜像（直接发版：改的是 pod template，控制器会滚一次）。
     * <p>空白校验在本层：这些请求发出去必然失败（K8s 会拒或拉不到镜像），且都改的是别人的工作负载。
     * <p>有意<b>不</b>跑 §5 校验，理由同 {@link #meshToggle}：这不是规格提交，只改一个字段。
     */
    public WorkloadDTO updateImage(String name, WorkloadImageRequest req) {
        if (!StringUtils.hasText(req.getContainerName())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "容器名不能为空");
        }
        if (!StringUtils.hasText(req.getImage())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "镜像不能为空");
        }
        return workloadClient.updateImage(name, req.getTenantId(), req.getClusterId(), req.getNamespace(),
                req.getContainerName().trim(), req.getImage().trim());
    }

    /** 只请求列表中选定实例的历史，实际资源归属由执行面核对。 */
    public List<WorkloadRevisionDTO> revisions(String name, String tenantId, String clusterId, String namespace,
                                               String kind, String uid) {
        validateHistoryTarget(kind, uid);
        return workloadClient.revisions(name, tenantId, clusterId, namespace, kind, uid);
    }

    /** 回滚使用与历史查询一致的对象身份，执行面重新核对线上对象及版本。 */
    public WorkloadDTO rollback(String name, WorkloadRollbackRequest req) {
        if (req.getRevision() == null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "必须指定要回滚到的版本号");
        }
        validateHistoryTarget(req.getKind(), req.getUid());
        // 租户和集群限定访问范围，类型和 UID 限定该范围内允许回滚的具体实例。
        return workloadClient.rollback(name, req.getTenantId(), req.getClusterId(), req.getNamespace(),
                req.getKind(), req.getUid(), req.getRevision());
    }

    /** 旧页面只传名称时无法确定用户选中了哪个实例，不能继续下发。 */
    private void validateHistoryTarget(String kind, String uid) {
        if (!StringUtils.hasText(kind) || !StringUtils.hasText(uid)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "请刷新工作负载列表后重新选择对象");
        }
        if (!Set.of("deployment", "statefulset", "daemonset").contains(kind.toLowerCase(Locale.ROOT))) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "不支持的工作负载类型");
        }
    }

    /**查询 YAML（只读展示）：跨 kind 由 k8s-server 按 name 解析，本层纯组装 DTO */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /**删除（跨 kind 查找）：无业务规则，纯组装 DTO 后透传 */
    public void delete(String name, String tenantId, String clusterId, String namespace) {
        k8s.delete(dto(name, tenantId, clusterId, namespace));
    }

    /**查询 DTO：apiPath 内置于 DTO */
    private WorkloadDTO dto(String name, String tenantId, String clusterId, String namespace) {
        WorkloadDTO d = new WorkloadDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }

    /**列出工作负载（三种 kind 合并）并填充各自对外暴露的 NodePort/LB Service 端口 */
    public List<WorkloadDTO> list(WorkloadDTO query) {
        // 在查询限定的范围内取得工作负载，随后批量查询可关联的服务。
        List<WorkloadDTO> workloads = k8s.list(query);

        // 限定在工作负载查询使用的租户、集群和命名空间内。
        ServiceDTO svc = new ServiceDTO();
        svc.setTenantId(query.getTenantId());
        svc.setClusterId(query.getClusterId());
        svc.setNamespace(query.getNamespace());
        svc.setFieldSelector("spec.type="+ ServiceType.NodePort.getType());

        // 列表先查询 NodePort 类型的服务，作为所有工作负载共用的候选。
        List<ServiceDTO> nodePortList = k8s.list(svc);
        svc.setFieldSelector("spec.type="+ ServiceType.LoadBalancer.getType());
        // 同一范围再查询 LoadBalancer 服务，避免按工作负载逐个读取。
        List<ServiceDTO> loadBalancerList = k8s.list(svc);

        // 两类候选合并后统一按选择器匹配，无需逐个查询 Pod。
        List<ServiceDTO> serviceList = Stream.concat(nodePortList.stream(), loadBalancerList.stream())
                .toList();

        for (WorkloadDTO w : workloads) {
            // 用工作负载的选择器匹配两类候选服务，保留有端口信息的结果。
            w.setExposedServices(exposeFor(w, serviceList));
        }
        return workloads;
    }

    /** 跨类型查询工作负载详情，并补充同一范围内选择器匹配的 Service 和端口。 */
    public WorkloadDTO get(WorkloadDTO query) {
        WorkloadDTO w = k8s.get(query);
        if (w == null) {
            return null;
        }
        ServiceDTO q = new ServiceDTO();
        q.setTenantId(query.getTenantId());
        q.setClusterId(query.getClusterId());
        q.setNamespace(query.getNamespace());

        // 详情使用当前范围内全部 Service 作为候选，不像列表只查询两种对外暴露类型。
        w.setExposedServices(exposeFor(w, k8s.list(q)));
        return w;
    }

    /**
     * 将候选 Service 的选择器与工作负载选择器比对，候选类型由调用方决定。
     * 只收录声明了服务端口的条目，未分配 NodePort 时仍保留服务端口。
     */
    private List<WorkloadDTO.ExposedService> exposeFor(WorkloadDTO w, List<ServiceDTO> services) {
        Map<String, String> matchLabels = w.getSelector();
        if (matchLabels == null || matchLabels.isEmpty() || services == null) {
            return Collections.emptyList();
        }

        List<WorkloadDTO.ExposedService> out = new ArrayList<>();
        for (ServiceDTO s : services) {
            // Service 选择器的每一项都要在工作负载选择器中匹配，空选择器不参与关联。
            if (!selectorMatches(s.getSelector(), w.getSelector())) {
                continue;
            }
            // 端口列表只保留声明了服务端口的项，未分配 NodePort 时仍可展示。
            List<WorkloadDTO.ExposedPort> ports = exposedPorts(s);
            if (ports.isEmpty()) {
                continue;
            }
            WorkloadDTO.ExposedService es = new WorkloadDTO.ExposedService();
            es.setName(s.getName());
            es.setType(s.getType());
            es.setPorts(ports);
            out.add(es);
        }
        return out;
    }

    /** 按 Service 声明的顺序返回服务端口及对应的 NodePort。 */
    private static List<WorkloadDTO.ExposedPort> exposedPorts(ServiceDTO service) {
        List<WorkloadDTO.ExposedPort> ports = new ArrayList<>();
        if (service.getPorts() == null) {
            return ports;
        }
        for (ServicePortDTO port : service.getPorts()) {
            if (port.getPort() == null) {
                continue;
            }
            WorkloadDTO.ExposedPort exposed = new WorkloadDTO.ExposedPort();
            exposed.setPort(port.getPort());
            exposed.setNodePort(port.getNodePort());
            ports.add(exposed);
        }
        return ports;
    }

    /** required ⊆ actual（每个 k=v 都相等）；空 required 视为不匹配 */
    private boolean selectorMatches(Map<String, String> required, Map<String, String> actual) {
        if (required == null || required.isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> e : required.entrySet()) {
            if (!e.getValue().equals(actual.get(e.getKey()))) {
                return false;
            }
        }
        return true;
    }



    /** 创建工作负载（kind 在 body）。 */
    public WorkloadDTO create(WorkloadDTO dto) {
        // 先检查模板字段和卷引用，按资源类型整理不适用的配置。
        validator.validate(dto);
        // 新建没有原模板，按本次配置检查网格、固定 IP 和观测组件需求。
        requireComponentsForTemplate(dto, null);
        // 只有新建的卷模板需要供应新卷。已有 PVC 挂载和编辑其他字段不受此检查影响。
        if (dto.getVolumeClaimTemplates() != null && !dto.getVolumeClaimTemplates().isEmpty()) {
            List<StorageClassProvisionerDTO> classes = storageClasses.provisioners(dto.getClusterId());
            for (PvcTemplateDTO claim : dto.getVolumeClaimTemplates()) {
                // 每个卷模板都按目标集群提供的存储类检查，未指定时走默认类规则。
                StorageClassService.requireClass(classes, claim.getStorageClassName(), "创建工作负载卷模板");
            }
        }
        // 使用非默认服务账号时按需追加平台拉取凭据，保留原有引用。
        ensureRegistryPullSecret(dto.getPodTemplate());
        return k8s.create(dto);
    }

    /** 更新工作负载（整 spec 替换，保留 selector/name）。 */
    public WorkloadDTO update(WorkloadDTO dto) {
        if (Boolean.TRUE.equals(dto.getReplicasOnly())) {
            // 仅修改副本数的请求直接下发，跳过整份 Pod 模板的校验和改写。
            return k8s.update(dto);
        }
        if (dto.getPodTemplate() == null) {
            graftExistingSpec(dto); // 仅伸缩快捷（无 Pod 模板）：先取现有规格，否则校验会以「缺少 Pod 模板」拒绝
        }
        validator.validate(dto);
        // 只有新规格里出现了依赖组件的开关才去读线上现值比对 —— 绝大多数编辑不多打一次集群
        if (templateOpensAnything(dto)) {
            // 读取线上模板作为比较基线，只对本次新启用的能力执行门禁检查。
            requireComponentsForTemplate(dto, k8s.get(dto));
        }
        // 完整更新沿用创建时的拉取凭据补充规则，同名引用不重复追加。
        ensureRegistryPullSecret(dto.getPodTemplate());
        return k8s.update(dto);
    }

    // ==================== 组件门禁（2026-11-07：没装不让开启，已开启的允许关闭） ====================

    /**
     * 整对象 create/update 也能直接写 istio 标签与 OTel 注入注解（编辑器的网格模块、YAML 往返），
     * 不能只在两个开关端点上拦。按「新规格相对线上现值是不是在开启」判：
     * 新建 = 相对空；更新 = 相对 {@code existing}（读不到按空处理，从严）。
     */
    private void requireComponentsForTemplate(WorkloadDTO next, WorkloadDTO existing) {
        PodTemplateDTO nt = next.getPodTemplate();
        PodTemplateDTO ot = existing == null ? null : existing.getPodTemplate();
        if (nt != null && CalicoService.addsValues(nt.getStaticIps(), ot == null ? null : ot.getStaticIps())) {
            featureGuard.require(next.getClusterId(), "network", "为工作负载指定 Calico 固定 IP");
        }
        // 合并工作负载和模板标签，同名键以 Pod 模板为准。
        Map<String, String> nl = templateLabels(next);
        Map<String, String> ol = ot == null ? null : ot.getLabels();
        // 比对前后数据面模式和 waypoint 选择，新增网格依赖时才要求组件可用。
        if (ComponentFeatureGuard.opensAmbient(labelOf(nl, LABEL_DATAPLANE_MODE), labelOf(ol, LABEL_DATAPLANE_MODE),
                labelOf(nl, LABEL_USE_WAYPOINT), labelOf(ol, LABEL_USE_WAYPOINT))) {
            featureGuard.require(next.getClusterId(), ComponentFeatureGuard.AMBIENT_MESH, "将工作负载纳入 ambient 网格");
        }
        Map<String, Object> na = nt == null ? null : nt.getAnnotations();
        Map<String, Object> oa = ot == null ? null : ot.getAnnotations();
        // 分别解析新旧注解中的采集方式，已有功能关闭时不触发新接入检查。
        requireOtel(next.getClusterId(), otelUsage(oa), otelUsage(na));
    }

    // WorkloadConverter.buildTemplate 先复制工作负载标签，再以 Pod 模板同名标签覆盖。
    private static Map<String, String> templateLabels(WorkloadDTO dto) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (dto.getLabels() != null) {
            labels.putAll(dto.getLabels());
        }
        PodTemplateDTO pt = dto.getPodTemplate();
        if (pt != null && pt.getLabels() != null) {
            labels.putAll(pt.getLabels());
        }
        return labels;
    }

    /** 新规格里有没有任何「依赖组件的开关」处于开启值（没有就不必读线上现值比对） */
    private static boolean templateOpensAnything(WorkloadDTO dto) {
        PodTemplateDTO pt = dto.getPodTemplate();
        if (pt == null) {
            return false;
        }
        Map<String, String> l = templateLabels(dto);
        // 预判目标配置是否涉及网格、固定 IP 或观测能力，决定是否需要额外读取线上模板。
        return ComponentFeatureGuard.opensAmbient(labelOf(l, LABEL_DATAPLANE_MODE), null, labelOf(l, LABEL_USE_WAYPOINT), null)
                || CalicoService.addsValues(pt.getStaticIps(), null)
                || !OtelInjection.Usage.OFF.equals(otelUsage(pt.getAnnotations()));
    }

    private static String labelOf(Map<String, String> labels, String key) {
        return labels == null ? null : labels.get(key);
    }

    /** 任意语言注解均可能触发注入；Instrumentation 可以是本命名空间的名字或 namespace/name。 */
    private static OtelInjection.Usage otelUsage(Map<String, ?> annotations) {
        if (annotations == null) {
            return OtelInjection.Usage.OFF;
        }
        boolean tracing = false, appLogs = false;
        for (Map.Entry<String, ?> entry : annotations.entrySet()) {
            if (!entry.getKey().startsWith(OTEL_INJECT_PREFIX) || !injectEnabled(entry.getValue())) {
                continue;
            }
            String ref = String.valueOf(entry.getValue()).trim();
            String name = ref.substring(ref.lastIndexOf('/') + 1);
            boolean logsOnly = "platform-instrumentation-logs".equals(name);
            tracing |= !logsOnly;
            appLogs |= logsOnly || "platform-instrumentation-all".equals(name);
        }
        return new OtelInjection.Usage(tracing, appLogs, injectEnabled(annotations.get(OTEL_SIDECAR_ANNOTATION)));
    }

    private void requireOtel(String clusterId, OtelInjection.Usage before, OtelInjection.Usage after) {
        if (after.startsCollection(before)) {
            featureGuard.require(clusterId, ComponentFeatureGuard.OTEL_COLLECTION, "开启链路追踪或应用日志探针");
        }
        if (after.startsLogs(before)) {
            featureGuard.require(clusterId, ComponentFeatureGuard.OTEL_LOGS, "开启日志采集");
        }
    }

    private static boolean injectEnabled(Object value) {
        if (value == null) {
            return false;
        }
        String v = String.valueOf(value).trim();
        return !v.isEmpty() && !"false".equalsIgnoreCase(v);
    }

    /** 平台的默认拉取凭据 Secret 名（与 {@link RegistryPullSecretService} 同一个，别各写一份） */
    private static final String PULL_SECRET_NAME = RegistryPullSecretService.SECRET_NAME;

    private static final String DEFAULT_SERVICE_ACCOUNT = "default";

    /**
     * 兜底：显式指定了**别的** ServiceAccount 时，把平台的拉取凭据补进 pod 模板。
     *
     * <p>为什么是"别的 SA 才补"：ServiceAccount admission 只合并 **Pod 所用那个 SA** 的
     * imagePullSecrets，`default` 上挂的那条继承不到。
     *
     * <p>为什么这条几乎触发不到：平台没有 ServiceAccount 管理页，租户在命名空间里建不了 SA，
     * 填任何名字 Pod 都起不来（编辑器里的输入框已去掉）。留着是为了将来应用编排 chart
     * 自带 SA 时不至于拉不下来镜像。
     *
     * <p>不需要在这里判 helm 托管：那类工作负载由 k8s-server 的 {@code ManagedResourceGuard}
     * 在写入前直接拒掉 —— 能走到写入的，正好就是该注入的那些。
     */
    static void ensureRegistryPullSecret(PodTemplateDTO podTemplate) {
        PodSpecDTO spec = podTemplate == null ? null : podTemplate.getSpec();
        if (spec == null) {
            return;
        }
        String sa = spec.getServiceAccountName();
        if (!StringUtils.hasText(sa) || DEFAULT_SERVICE_ACCOUNT.equals(sa)) {
            return;
        }

        List<ImagePullSecretRefDTO> refs = spec.getImagePullSecrets();
        if (refs != null && refs.stream().anyMatch(r -> PULL_SECRET_NAME.equals(r.getName()))) {
            return;   // 幂等：已经有平台那条
        }
        List<ImagePullSecretRefDTO> next = new ArrayList<>(refs == null ? List.of() : refs);
        ImagePullSecretRefDTO ref = new ImagePullSecretRefDTO();
        ref.setName(PULL_SECRET_NAME);
        next.add(ref);
        spec.setImagePullSecrets(next);
    }

    /**暂停/恢复 Deployment 更新（spec.paused）。编排在本层：取完整对象 → 翻 paused → 走 update（保留 replicas/minReadySeconds 等，不误缩放）。仅 Deployment 支持。 */
    public WorkloadDTO pause(WorkloadDTO query) {
        WorkloadDTO existing = k8s.get(query);
        if (existing == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "工作负载不存在: " + query.getName());
        }
        if (!"deployment".equalsIgnoreCase(existing.getKind())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "仅 Deployment 支持暂停/恢复更新");
        }
        existing.setPaused(Boolean.TRUE.equals(query.getPaused()));
        return update(existing);
    }

    // ==================== ambient 开关（B3 §11.3，列表快捷开关 + 编辑器模块共用） ====================

    /**
     * 只翻转 pod template 的两个 istio 保留 label（{@code istio.io/dataplane-mode} / {@code istio.io/use-waypoint}），
     * 其余字段一律取线上现值回写。三态语义见 {@link WorkloadMeshToggleRequest} 的类注释。
     *
     * <h2>为什么单独开一个端点，而不让前端走整对象 update</h2>
     * 列表页的开关只该改这两个 label，却要先把整个工作负载读回来、再整份提交 —— 任何一个用户看不见的字段
     * 在往返中被改写，都是拿"点一下开关"当借口动了别人的工作负载。放服务端做，读-改-写在一个事务性的调用里，
     * 前端连完整对象都不必持有。
     *
     * <h2>为什么不跑 §5 硬约束校验</h2>
     * {@link WorkloadValidator} 校验的是"工作负载规格该长什么样"，是 create/update 的入口规则。本操作既不改规格
     * 也不改结构，只加/删两个 label —— 让一个集群里已经跑着的、但不符合平台规格约束（例如 kubectl 直接建的）
     * 工作负载因为"开关 ambient"而被拒，是把校验用错了地方。规格本身不受影响：读回来什么样，回写就什么样。
     * <b>副作用是已知且有意的</b>：这类工作负载仍无法通过本平台编辑（update 照旧校验），但能把 ambient 打开。
     *
     * <h2>滚动更新</h2>
     * 改的是 pod template → 控制器会滚一次新 ReplicaSet，存量 Pod 要重建后才带新 label。前端开关旁须提示。
     */
    public WorkloadDTO meshToggle(WorkloadMeshToggleRequest req) {
        if (req.getDataplaneMode() == null && req.getUseWaypoint() == null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "dataplaneMode 与 useWaypoint 至少要传一个（null = 不动，空串 = 移除该 label）");
        }
        requireDataplaneMode(req.getDataplaneMode());

        WorkloadDTO query = dto(req.getName(), req.getTenantId(), req.getClusterId(), req.getNamespace());
        query.setKind(req.getKind()); // 可不传：k8s-server 按 name 跨 kind 查找
        WorkloadDTO existing = k8s.get(query);
        if (existing == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "工作负载不存在: " + req.getName());
        }
        if (existing.getPodTemplate() == null) {
            existing.setPodTemplate(new PodTemplateDTO());
        }
        Map<String, String> labels = existing.getPodTemplate().getLabels() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(existing.getPodTemplate().getLabels());
        // 组件门禁先于 waypoint 校验：没装 Istio 时该报「没装」，而不是「waypoint 不存在」
        if (ComponentFeatureGuard.opensAmbient(req.getDataplaneMode(), labels.get(LABEL_DATAPLANE_MODE),
                req.getUseWaypoint(), labels.get(LABEL_USE_WAYPOINT))) {
            featureGuard.require(req.getClusterId(), ComponentFeatureGuard.AMBIENT_MESH, "将工作负载纳入 ambient 网格");
        }
        requireWaypointTargetable(req);
        // 规整掉取消开关时留下的空值：pod template 里挂一个空串 label 是无效/无意义的元数据
        labels.values().removeIf(v -> v == null || v.isBlank());
        applyMeshLabel(labels, LABEL_DATAPLANE_MODE, req.getDataplaneMode());
        applyMeshLabel(labels, LABEL_USE_WAYPOINT, req.getUseWaypoint());
        existing.getPodTemplate().setLabels(labels.isEmpty() ? null : labels);
        // 旧版编辑器将网格标签写在工作负载本身。清空 Pod 标签时避免再次继承旧值。
        if (existing.getLabels() != null) {
            LinkedHashMap<String, String> meta = new LinkedHashMap<>(existing.getLabels());
            if (req.getDataplaneMode() != null) {
                meta.remove(LABEL_DATAPLANE_MODE);
            }
            if (req.getUseWaypoint() != null) {
                meta.remove(LABEL_USE_WAYPOINT);
            }
            existing.setLabels(meta);
        }
        return k8s.update(existing);
    }

    // ==================== OTel 可观测接入（批次一） ====================

    /**
     * 打开/关闭工作负载的 OTel 接入。只改 PodTemplate 的注入注解与主容器的 {@code OTEL_SERVICE_NAME}，
     * 其余字段取线上现值回写（同 {@link #meshToggle} 的道理：不拿一个开关当借口改动别人的工作负载）。
     *
     * <p>语言/组合 → Instrumentation：只追踪 {@code platform-instrumentation}、
     * 只日志 {@code platform-instrumentation-logs}、两者都要 {@code platform-instrumentation-all}。
     * 切换语言时会先移除所有语言注解，不会残留上一个运行时的注入。
     *
     * <p>关闭（tracing/logs 都为 false）只移除平台管的注入注解；用户自己的
     * {@code OTEL_SERVICE_NAME} 等字段不动。
     */
    public WorkloadDTO observability(WorkloadObservabilityRequest req) {
        String serviceName = StringUtils.hasText(req.getServiceName()) ? req.getServiceName().trim() : req.getName();
        // 校验与注解 / env 计算都在 OtelInjection（先于读集群：参数错了不发请求）
        OtelInjection.Plan plan = OtelInjection.plan(req.getLanguage(), req.isTracing(), req.isLogs(),
                req.getLogMode(), req.getLogFile(), req.getSampling(), serviceName);

        WorkloadDTO query = dto(req.getName(), req.getTenantId(), req.getClusterId(), req.getNamespace());
        query.setKind(req.getKind());
        WorkloadDTO existing = k8s.get(query);
        if (existing == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "工作负载不存在: " + req.getName());
        }
        if (existing.getPodTemplate() == null) {
            existing.setPodTemplate(new PodTemplateDTO());
        }
        // 与整对象更新复用相同判据。调整采样率、关闭已有采集不要求组件可用。
        Map<String, Object> current = existing.getPodTemplate().getAnnotations();
        // 将实际注解与本次注入计划分别转换为使用状态，按新增的采集功能检查依赖。
        requireOtel(req.getClusterId(), otelUsage(current), otelUsage(plan.podAnnotations()));
        Map<String, Object> annotations = existing.getPodTemplate().getAnnotations() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(existing.getPodTemplate().getAnnotations());
        // 先清掉所有语言的注入注解与平台自己的 sidecar 注解：切换语言 / 关闭 / 切日志方式时都不残留
        OTEL_INJECT_KEYS.values().forEach(annotations::remove);
        if (OTEL_SIDECAR_VALUE.equals(annotations.get(OTEL_SIDECAR_ANNOTATION))) {
            annotations.remove(OTEL_SIDECAR_ANNOTATION);
        }
        annotations.remove(OTEL_LOG_FILE_ANNOTATION);
        annotations.putAll(plan.podAnnotations());
        existing.getPodTemplate().setAnnotations(annotations.isEmpty() ? null : annotations);

        if (plan.logMountDir() != null) {
            // 文件采集挂到指定容器，未指定容器名时取第一个普通容器。
            ContainerDTO container = targetContainer(existing, req.getContainerName());
            // 在 Pod 模板上准备共享日志卷，遇到同名且非 emptyDir 的卷时拒绝覆盖。
            ensureLogVolume(existing.getPodTemplate());
            // 将该卷以可写方式挂到采集目录，已有同名挂载时更新路径。
            ensureLogMount(container, plan.logMountDir());
        } else {
            // 不再使用文件采集时，按平台日志卷名清理卷和各容器挂载。
            removeLogVolumeAndMounts(existing.getPodTemplate());
        }

        String name = plan.env().get(OTEL_SERVICE_NAME_ENV);
        if (name != null) {
            // 将观测服务名写入选定容器，已有同名环境变量时覆盖其值。
            setServiceNameEnv(existing, req.getContainerName(), name);
        }
        // 采样率：有就写工作负载级 env（覆盖组件默认），没有则移除，回到组件采样率
        setSamplingEnvs(existing, req.getContainerName(), plan.env());
        // 将注解、卷挂载和环境变量修改合并到同一份工作负载后提交更新。
        return k8s.update(existing);
    }

    /** 主容器（containerName 空 = 第一个）；不存在就明确报错 */
    private static ContainerDTO targetContainer(WorkloadDTO workload, String containerName) {
        PodSpecDTO spec = workload.getPodTemplate().getSpec();
        if (spec == null || spec.getContainers() == null || spec.getContainers().isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "工作负载没有容器，无法写入可观测配置");
        }
        if (StringUtils.hasText(containerName)) {
            return spec.getContainers().stream()
                    .filter(c -> containerName.trim().equals(c.getName()))
                    .findFirst()
                    .orElseThrow(() -> new CloudPlatformException(
                            EnumResponseType.BEAN_VALIDATION_EXCEPTION, "容器不存在：" + containerName));
        }
        return spec.getContainers().get(0);
    }

    /** 把 OTEL_SERVICE_NAME 写到指定容器（空 = 第一个）；同名 env 覆盖，不重复追加 */
    private static void setServiceNameEnv(WorkloadDTO workload, String containerName, String value) {
        ContainerDTO container = targetContainer(workload, containerName);
        List<EnvDTO> envs = container.getEnvs() == null
                ? new ArrayList<>() : new ArrayList<>(container.getEnvs());
        EnvDTO target = envs.stream()
                .filter(e -> OTEL_SERVICE_NAME_ENV.equals(e.getName()))
                .findFirst().orElse(null);
        if (target == null) {
            target = new EnvDTO();
            target.setName(OTEL_SERVICE_NAME_ENV);
            envs.add(target);
        }
        // 平台写入的是字面值：若用户原来用 valueFrom 提供同名变量，这里改成字面值
        target.setValue(value);
        target.setValueFrom(null);
        container.setEnvs(envs);
    }

    /**
     * 工作负载级采样率：写 {@code OTEL_TRACES_SAMPLER=parentbased_traceidratio} +
     * {@code OTEL_TRACES_SAMPLER_ARG=<比例>}；{@code sampling == null} 时移除这两个 env。
     *
     * <p>为什么这样能覆盖组件默认：operator 注入 Instrumentation 的 sampler 时，
     * **容器里已有同名 env 就整块跳过**（v0.161.0 {@code internal/instrumentation/sdk.go}）。
     */
    private static void setSamplingEnvs(WorkloadDTO workload, String containerName, Map<String, String> planEnv) {
        ContainerDTO container = targetContainer(workload, containerName);
        List<EnvDTO> envs = container.getEnvs() == null
                ? new ArrayList<>() : new ArrayList<>(container.getEnvs());
        envs.removeIf(env -> OTEL_TRACES_SAMPLER_ENV.equals(env.getName())
                || OTEL_TRACES_SAMPLER_ARG_ENV.equals(env.getName()));
        for (String key : List.of(OTEL_TRACES_SAMPLER_ENV, OTEL_TRACES_SAMPLER_ARG_ENV)) {
            if (planEnv.containsKey(key)) {
                envs.add(otelEnv(key, planEnv.get(key)));
            }
        }
        container.setEnvs(envs);
    }

    private static EnvDTO otelEnv(String name, String value) {
        EnvDTO env = new EnvDTO();
        env.setName(name);
        env.setValue(value);
        return env;
    }

    /** 文件日志的平台卷（emptyDir）；同名卷不是 emptyDir → 拒绝，避免覆盖用户卷 */    private static void ensureLogVolume(PodTemplateDTO podTemplate) {
        PodSpecDTO spec = podTemplate.getSpec();
        if (spec == null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "工作负载没有 Pod 规格，无法接入文件日志");
        }
        List<VolumeDTO> volumes = spec.getVolumes() == null
                ? new ArrayList<>() : new ArrayList<>(spec.getVolumes());
        VolumeDTO hit = volumes.stream()
                .filter(v -> OTEL_LOG_VOLUME.equals(v.getName()))
                .findFirst().orElse(null);
        if (hit != null && !"emptyDir".equalsIgnoreCase(hit.getType())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "工作负载已有同名卷 " + OTEL_LOG_VOLUME + "（不是 emptyDir），无法接入文件日志");
        }
        if (hit == null) {
            VolumeDTO volume = new VolumeDTO();
            volume.setName(OTEL_LOG_VOLUME);
            volume.setType("emptyDir");
            volume.setEmptyDir(new EmptyDirVolumeDTO());
            volumes.add(volume);
        }
        spec.setVolumes(volumes);
    }

    private static void ensureLogMount(ContainerDTO container, String directory) {
        List<VolumeMountDTO> mounts = container.getVolumeMounts() == null
                ? new ArrayList<>() : new ArrayList<>(container.getVolumeMounts());
        VolumeMountDTO hit = mounts.stream()
                .filter(m -> OTEL_LOG_VOLUME.equals(m.getName()))
                .findFirst().orElse(null);
        if (hit == null) {
            hit = new VolumeMountDTO();
            hit.setName(OTEL_LOG_VOLUME);
            mounts.add(hit);
        }
        hit.setMountPath(directory);
        hit.setReadOnly(false);
        container.setVolumeMounts(mounts);
    }

    /** 停用文件日志时，按平台约定的卷名移除卷及普通容器、初始化容器上的对应挂载。 */
    private static void removeLogVolumeAndMounts(PodTemplateDTO podTemplate) {
        PodSpecDTO spec = podTemplate.getSpec();
        if (spec == null) {
            return;
        }
        if (spec.getVolumes() != null) {
            List<VolumeDTO> volumes = spec.getVolumes().stream()
                    .filter(v -> !OTEL_LOG_VOLUME.equals(v.getName())).toList();
            spec.setVolumes(volumes.isEmpty() ? null : volumes);
        }
        // 移除日志卷时同时清理普通容器和初始化容器的挂载，避免留下对已删除卷的引用。
        List<ContainerDTO> all = new ArrayList<>();
        if (spec.getContainers() != null) {
            all.addAll(spec.getContainers());
        }
        if (spec.getInitContainers() != null) {
            all.addAll(spec.getInitContainers());
        }
        for (ContainerDTO c : all) {
            if (c.getVolumeMounts() == null) {
                continue;
            }
            List<VolumeMountDTO> mounts = c.getVolumeMounts().stream()
                    .filter(m -> !OTEL_LOG_VOLUME.equals(m.getName())).toList();
            c.setVolumeMounts(mounts.isEmpty() ? null : mounts);
        }
    }

    /** null=不动；空串=移除；有值=覆写（去空格） */
    private static void applyMeshLabel(Map<String, String> labels, String key, String value) {
        if (value == null) {
            return;
        }
        if (value.isBlank()) {
            labels.remove(key);
        } else {
            labels.put(key, value.trim());
        }
    }

    /** dataplane-mode 只认 Istio 的两个取值（null=不动 / 空串=移除 都放行） */
    private static void requireDataplaneMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return;
        }
        if (!DATAPLANE_MODES.contains(mode.trim())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "dataplane-mode 取值仅支持 " + String.join(" / ", DATAPLANE_MODES) + "，收到: " + mode);
        }
    }

    /**
     * use-waypoint 指定了具体 waypoint 名时，确认它<b>存在</b>且<b>能处理 Pod 直连流量</b> —— 两条都是
     * istio 静默失败的来源，用户以为 L7 生效了其实没有：
     * <ul>
     *   <li><b>不存在</b>：ztunnel 直接放行（官方：「指定的 waypoint 不存在或没有地址」→ 直接路由到目的地）</li>
     *   <li><b>类型不匹配</b>：Pod 上的 {@code use-waypoint} 只影响「最初目标是 Pod/VM IP」的流量，
     *       要求 waypoint 的 {@code istio.io/waypoint-for} 是 {@code workload} 或 {@code all}；
     *       平台建 waypoint 时的默认值恰是 {@code service}（官方默认），所以这个组合最容易踩</li>
     * </ul>
     * <p>{@code none} / 空 / null 不校验。查询本身失败（集群断开、租户 SA 的 K8s RBAC 未覆盖 gateway group）
     * 则<b>放行并记日志</b>：这是一次可随时改回的 label 写入，非破坏性操作，不该因为"查不到候选"而卡死；
     * 前端本就从下拉里选，写错的空间很小。<b>但查得到就必须拦住</b> —— 这两条错误用户从界面上看不出来。
     */
    private void requireWaypointTargetable(WorkloadMeshToggleRequest req) {
        String waypoint = req.getUseWaypoint();
        if (waypoint == null || waypoint.isBlank() || USE_WAYPOINT_NONE.equals(waypoint.trim())) {
            return;
        }
        String name = waypoint.trim();
        List<WaypointRefDTO> candidates;
        try {
            candidates = gatewayService.waypointRefs(req.getTenantId(), req.getClusterId(), req.getNamespace());
        } catch (Exception e) {
            log.warn("校验 waypoint 失败，沿用原放行策略，集群={}，命名空间={}，异常类型={}",
                    req.getClusterId(), req.getNamespace(), e.getClass().getSimpleName());
            return;
        }
        WaypointRefDTO hit = candidates.stream().filter(r -> name.equals(r.getName())).findFirst().orElse(null);
        if (hit == null) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "命名空间「" + req.getNamespace() + "」下不存在 waypoint Gateway「" + name + "」"
                            + (candidates.isEmpty() ? "（该命名空间还没有 waypoint Gateway）"
                            : "，现有：" + candidates.stream().map(WaypointRefDTO::getName).collect(Collectors.joining("、"))));
        }
        if (!GatewayService.canHandleWorkload(hit.getWaypointFor())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "waypoint「" + name + "」的 " + GatewayService.WAYPOINT_FOR_LABEL + " 是「" + hit.getWaypointFor()
                            + "」—— 它只处理发往服务的流量，Pod 上的 use-waypoint 不会生效（istio 会静默放行、"
                            + "L7 策略不执行）。要让工作负载级 L7 生效，该 waypoint 的类型必须是 workload 或 all；"
                            + "若目标是让整个命名空间的服务流量走 L7，请在「命名空间」页设置 use-waypoint。");
        }
    }

    /**仅伸缩请求（列表页伸缩快捷：只带 kind/name/namespace/replicas）：取现有资源并把完整规格嫁接到请求上，
     * 保留请求的身份字段与所请求的 replicas；资源不存在则抛 not-found。serviceName 由 k8s-server 侧沿用 existing，无需嫁接 */
    private void graftExistingSpec(WorkloadDTO dto) {
        WorkloadDTO existing = k8s.get(dto);
        if (existing == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "工作负载不存在: " + dto.getName());
        }
        dto.setPodTemplate(existing.getPodTemplate());
        // strategy / volumeClaimTemplates 同样被校验读取，且 k8s-server 整体替换时缺了会丢：请求未带则沿用 existing
        if (dto.getStrategy() == null) {
            dto.setStrategy(existing.getStrategy());
        }
        if (dto.getVolumeClaimTemplates() == null) {
            dto.setVolumeClaimTemplates(existing.getVolumeClaimTemplates());
        }
    }
}

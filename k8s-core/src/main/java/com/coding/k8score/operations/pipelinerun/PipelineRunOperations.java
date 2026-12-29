package com.coding.k8score.operations.pipelinerun;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.PipelineRunDTO;
import com.coding.k8score.converter.impl.pipeline.PipelineRunConverter;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8score.pipeline.PipelineCanvasOperations;
import com.coding.k8score.pipeline.PipelineCredentialFile;
import io.fabric8.kubernetes.api.model.KeyToPath;
import io.fabric8.kubernetes.api.model.KeyToPathBuilder;
import com.coding.k8score.pipeline.PipelineRenderer;
import io.fabric8.knative.pkg.apis.Condition;
import io.fabric8.kubernetes.api.model.EmptyDirVolumeSource;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimSpec;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaimVolumeSource;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.SecretVolumeSource;
import io.fabric8.kubernetes.api.model.VolumeResourceRequirements;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.Watch;
import io.fabric8.kubernetes.client.Watcher;
import io.fabric8.kubernetes.client.WatcherException;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.tekton.v1.ChildStatusReference;
import io.fabric8.tekton.v1.PipelineRun;
import io.fabric8.tekton.v1.PipelineRunSpec;
import io.fabric8.tekton.v1.PipelineSpec;
import io.fabric8.tekton.v1.StepState;
import io.fabric8.tekton.v1.SkippedTask;
import io.fabric8.tekton.v1.TaskRun;
import io.fabric8.tekton.v1.TaskRunResult;
import io.fabric8.tekton.v1.PipelineRunStatus;
import io.fabric8.tekton.v1.TaskRunStatus;
import com.coding.common.models.pipeline.PipelineImageArtifact;
import com.coding.common.models.pipeline.PipelineGitCommit;
import com.coding.common.models.pipeline.PipelineCacheStatusDTO;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.models.pipeline.PipelineRunSnapshotDTO;
import com.coding.common.models.pipeline.PipelineStepRefDTO;
import com.coding.k8score.util.KubernetesRejection;
import io.fabric8.tekton.v1.PipelineTask;
import io.fabric8.tekton.v1.PipelineWorkspaceDeclaration;
import io.fabric8.tekton.v1.WorkspacePipelineTaskBinding;
import io.fabric8.tekton.v1.WorkspaceBinding;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Tekton {@code PipelineRun} 操作（{@code tekton.dev/v1}，命名空间级、租户域）。
 *
 * <h2>⚠️ 本类最重要的不变量：只碰平台自己创建的 run</h2>
 * 集群里可能有**别人手工建的** {@code PipelineRun}（运维调试、别的 CI 系统）。
 * 平台会**删掉**归档完的 run —— 不带过滤的话就是删别人的东西，这是本批最容易造成事故的一处。
 * 所以 {@link #MANAGED_SELECTOR} 出现在每一个读与每一个写上，并且
 * {@link #assertManaged} 是最后一道闸（spec §4.1.1）。
 *
 * <p>⚠️ 读单对象的三条路（get / delete / yaml / cancel）走的是「先 get 再判标签」而不是
 * 带 selector 的 get —— K8s 的单对象 get 不支持 labelSelector。判标签这一步不能省：
 * 少了它，「看不见别人的 run」就只是 list 的假象，直接按名字打过来照样能删。
 */
@Slf4j
public class PipelineRunOperations implements NamespacedOperations<PipelineRunDTO> {

    public static final String MANAGED_LABEL = "app.kubernetes.io/managed-by";
    public static final String MANAGED_VALUE = "platform-system";
    public static final String MANAGED_SELECTOR = MANAGED_LABEL + "=" + MANAGED_VALUE;

    /** 工作区 PVC 的角色标签 —— 回收器与删除前的守卫都认它。 */
    public static final String WORKSPACE_ROLE_LABEL = "platform.pipeline/role";
    public static final String WORKSPACE_ROLE_VALUE = "workspace";
    /** 这块卷属于哪条运行（链上的第一次运行名）。 */
    public static final String WORKSPACE_RUN_LABEL = "platform.pipeline/run";
    /** 保留到什么时候（RFC3339 UTC）。回收器只解析这个注解。 */
    public static final String RETAIN_UNTIL_ANNOTATION = "platform.pipeline/retain-until";

    /**
     * 隐式共享 workspace 每次运行要的那块临时 PVC。
     *
     * <p>⚠️ 有意**不做成配置项**：它是一次运行的工作区大小，不是集群策略；平台也没有给用户
     * 「选 StorageClass / 定配额」的入口（spec 已定不做）。真要调的时候是改这里一行。
     * 用完即删（PipelineRun 被归档删除时级联）。
     */
    static final String WORKSPACE_STORAGE = "1Gi";

    /**
     * 存本次运行凭据的那个 Secret 的名字。**由 k8s-server 在创建 PipelineRun 之前建好** ——
     * 两边必须算出同一个名字，所以它是这里的一个常量式方法，不是两处各自的拼接。
     */
    public static String credsSecretName(String runName) {
        return "platform-pipeline-creds-" + runName;
    }

    /** 依赖缓存卷的名字。**每个命名空间一块**，平台建、**跨运行保留**（跑完不删）。 */
    public static final String CACHE_PVC = "platform-pipeline-cache";

    /** 缓存卷大小（用户 2026-10-15 定）。这是缓存不是仓库：满了就构建自己失败，不会咬到别人。 */
    public static final String CACHE_STORAGE = "10Gi";

    /**
     * 等缓存卷绑定的上限，**只在刚创建那一次等**。
     *
     * <p>等到了这次就能用上缓存；等不到就这一次先不用（下次再说）。
     * 给不了共享卷的集群（只有块存储的）会一直 Pending —— 那时之后每次都是立即返回「不可用」。
     */
    private static final long CACHE_BIND_WAIT_MS = 8_000;

    /**
     * 这次运行到底用不用得上缓存卷 —— 看渲染出来的 spec 里**有没有声明** {@code cache} workspace。
     * 没声明的运行连一次 GET 都不发（绝大多数流水线用不到缓存）。
     */
    private static boolean declaresCache(PipelineRun pr) {
        PipelineSpec spec = pr.getSpec() == null ? null : pr.getSpec().getPipelineSpec();
        if (spec == null || spec.getWorkspaces() == null) {
            return false;
        }
        return spec.getWorkspaces().stream()
                .anyMatch(w -> PipelineRenderer.CACHE_WORKSPACE.equals(w.getName()));
    }

    /**
     * 确保命名空间里那块缓存卷**可用**，可用返回 claim 名，否则 {@code null}（调用方退化成空目录）。
     *
     * <p>⚠️ 一律按 {@code ReadWriteMany} 建 —— 「共享缓存」的前提就是多个 Pod 能同时挂它。
     * 只有块存储（RWO）的集群会让它一直 Pending：那时这里**永远返回 null**，
     * 也就是缓存自动关闭、每次都重下，而不是让某次运行卡在挂载上或直接判失败（用户 2026-10-15 定的降级）。
     */
    private String ensureCachePvc(String namespace) {
        PersistentVolumeClaim pvc = client.persistentVolumeClaims().inNamespace(namespace)
                .withName(CACHE_PVC).get();
        if (pvc == null) {
            pvc = createCachePvc(namespace);
            pvc = pvc == null ? null : waitForBound(namespace);
        }
        if (pvc == null || pvc.getMetadata() == null
                || pvc.getMetadata().getDeletionTimestamp() != null) {
            // 删除中（刚点过「清缓存」）：名字还被占着，这次不带缓存，下次运行会重建一块空的
            return null;
        }
        return isBound(pvc) ? CACHE_PVC : null;
    }

    /**
     * 构建缓存现在什么状态（页面上的「构建缓存」那一行读它）。
     *
     * <p>⚠️ 三种「不可用」要分清楚，因为**用户能做的事不一样**：
     * 没建（等第一次用到缓存的运行自动建）、正在删（刚清过，下次运行重建）、
     * 绑不上（这个集群的存储不支持共享卷 —— 那就不该建，得靠集群侧解决）。
     */
    public PipelineCacheStatusDTO cacheStatus(String namespace) {
        PersistentVolumeClaim pvc = client.persistentVolumeClaims().inNamespace(namespace)
                .withName(CACHE_PVC).get();
        if (pvc == null) {
            return new PipelineCacheStatusDTO(false, false, CACHE_PVC, CACHE_STORAGE,
                    "还没建 —— 第一次用到缓存的运行会自动建一块 " + CACHE_STORAGE + " 的共享卷");
        }
        if (pvc.getMetadata() != null && pvc.getMetadata().getDeletionTimestamp() != null) {
            return new PipelineCacheStatusDTO(false, true, CACHE_PVC, CACHE_STORAGE,
                    "正在删除（刚清过）—— 下次运行会重建一块空的");
        }
        if (!isBound(pvc)) {
            return new PipelineCacheStatusDTO(false, true, CACHE_PVC, CACHE_STORAGE,
                    "卷绑不上（当前 " + phaseOf(pvc) + "）—— 这个集群的存储大概不支持共享卷"
                            + "（ReadWriteMany），所以缓存自动关闭：照样能跑，只是每次都重下依赖");
        }
        return new PipelineCacheStatusDTO(true, true, CACHE_PVC, capacityOf(pvc), null);
    }

    /**
     * 清掉这个命名空间的构建缓存（删那块卷，下次运行自动重建一块空的）。
     *
     * <p>⚠️ 删的是**卷**而不是里面的文件：要精确清目录就得起一个 Pod 去 {@code rm -rf}，
     * 那比删卷重得多。代价是「正在跑的运行会失去自己的缓存挂载点」—— 所以调用方要先确认。
     * 删不掉（还有 Pod 挂着）就让它抛，别假装成功。
     */
    public void clearCache(String namespace) {
        client.persistentVolumeClaims().inNamespace(namespace).withName(CACHE_PVC).delete();
    }

    private static String phaseOf(PersistentVolumeClaim pvc) {
        return pvc.getStatus() == null ? "Pending" : String.valueOf(pvc.getStatus().getPhase());
    }

    private static String capacityOf(PersistentVolumeClaim pvc) {
        if (pvc.getStatus() == null || pvc.getStatus().getCapacity() == null) {
            return CACHE_STORAGE;
        }
        Quantity q = pvc.getStatus().getCapacity().get("storage");
        // Quantity 的 toString 不保证是原串，拼 amount+format 才是稳定的 "10Gi"
        return q == null ? CACHE_STORAGE : q.getAmount() + (q.getFormat() == null ? "" : q.getFormat());
    }

    /** 见 {@link #CACHE_BIND_WAIT_MS}。 */
    private PersistentVolumeClaim waitForBound(String namespace) {        long deadline = System.currentTimeMillis() + CACHE_BIND_WAIT_MS;
        PersistentVolumeClaim pvc = null;
        while (System.currentTimeMillis() < deadline) {
            pvc = client.persistentVolumeClaims().inNamespace(namespace).withName(CACHE_PVC).get();
            if (pvc != null && isBound(pvc)) {
                return pvc;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
                Thread.currentThread().interrupt();
                return pvc;
            }
        }
        log.info("构建缓存卷在 {}ms 内没绑定上（这个集群可能给不了共享卷）—— 本次运行不带缓存：{}/{}",
                CACHE_BIND_WAIT_MS, namespace, CACHE_PVC);
        return pvc;
    }

    private static boolean isBound(PersistentVolumeClaim pvc) {
        return pvc.getStatus() != null && "Bound".equals(pvc.getStatus().getPhase());
    }

    /** 为流水线缓存准备持久卷声明。 */
    private PersistentVolumeClaim createCachePvc(String namespace) {
        VolumeResourceRequirements res = new VolumeResourceRequirements();
        res.setRequests(Map.of("storage", new Quantity(CACHE_STORAGE)));
        PersistentVolumeClaimSpec spec = new PersistentVolumeClaimSpec();
        spec.setAccessModes(List.of("ReadWriteMany"));
        spec.setResources(res);

        PersistentVolumeClaim pvc = new PersistentVolumeClaim();
        // ⚠️ 与 PipelineRun 的 metadata 同理：模型不保证初始化嵌套对象
        pvc.setMetadata(new ObjectMeta());
        pvc.getMetadata().setName(CACHE_PVC);
        pvc.getMetadata().setNamespace(namespace);
        pvc.getMetadata().setLabels(managedLabels(Map.of()));
        pvc.setSpec(spec);
        try {
            // 有意保留 create()（其余 Operations 已统一改 SSA，见 ServerSideApply）：
            // 这里要的是「必须新建」——409 AlreadyExists 是并发下的正常分支，不是 upsert。
            return client.persistentVolumeClaims().inNamespace(namespace).resource(pvc).create();
        } catch (KubernetesClientException e) {
            if (e.getCode() == 409) {
                // 并发两条运行同时建（AlreadyExists）—— 不是错，拿现成的那块
                return client.persistentVolumeClaims().inNamespace(namespace).withName(CACHE_PVC).get();
            }
            log.warn("创建构建缓存卷失败，本次运行不带缓存，命名空间={}，HTTP 状态={}，异常类型={}",
                    namespace, e.getCode(), e.getClass().getSimpleName());
            return null;
        }
    }

    private final KubernetesClient client;
    private final PipelineRunConverter converter;
    /** 画布渲染 —— platform-api 不碰 fabric8，所以创建时收到的是画布、渲染在这里做（spec §7 的改定块）。 */
    private final PipelineCanvasOperations canvasOps;

    /**
     * 失败/超时/取消的运行，其工作区保留多久（成功即删）。由
     * {@code KubernetesOperationsFactory} 从 {@code platform.pipeline.workspace.retention} 注入。
     */
    private final Duration workspaceRetention;

    /**
     * 配置流水线运行及其工作区。创建或续用工作区 PVC 时，按保留时长计算新的保留截止时间。
     *
     * @param client 运行流水线的集群客户端
     * @param converter 将集群中的运行记录转换为平台视图
     * @param canvasOps 将运行所用画布渲染为流水线定义
     * @param workspaceRetention 工作区保留时长，传入 {@code null} 时使用 24 小时
     */
    public PipelineRunOperations(KubernetesClient client, PipelineRunConverter converter,
                                 PipelineCanvasOperations canvasOps, Duration workspaceRetention) {
        this.client = client;
        this.converter = converter;
        this.canvasOps = canvasOps;
        this.workspaceRetention = workspaceRetention == null ? Duration.ofHours(24) : workspaceRetention;
    }

    /** 测试与老调用点的便捷构造器：默认 24 小时。 */
    public PipelineRunOperations(KubernetesClient client, PipelineRunConverter converter,
                                 PipelineCanvasOperations canvasOps) {
        this(client, converter, canvasOps, Duration.ofHours(24));
    }

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return "tekton.dev/v1";
    }

    /** 调用方的标签 + 平台标签。**平台标签最后写** —— 调用方覆盖不了它。 */
    public static Map<String, String> managedLabels(Map<String, String> extra) {
        Map<String, String> out = new HashMap<>(extra == null ? Map.of() : extra);
        out.put(MANAGED_LABEL, MANAGED_VALUE);
        return out;
    }

    /** 不是平台创建的一律拒 —— 读、删、取消都必须先过这里。 */
    public static void assertManaged(Map<String, String> labels, String name) {
        if (labels == null || !MANAGED_VALUE.equals(labels.get(MANAGED_LABEL))) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "该 PipelineRun 不是平台创建的，平台不会碰它：" + name);
        }
    }

    /** 平台标签与调用方给的 selector 用逗号连接（K8s 的 AND 语义）。 */
    private static String withManaged(String labelSelector) {
        return StringUtils.hasText(labelSelector)
                ? MANAGED_SELECTOR + "," + labelSelector
                : MANAGED_SELECTOR;
    }

    /**
     * 按查询条件列出 PipelineRun 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    @Override
    public List<PipelineRunDTO> list(String namespace, String labelSelector, String fieldSelector) {
        String ns = StringUtils.hasText(namespace) ? namespace : "";
        ListOptions options = new ListOptions();
        options.setLabelSelector(withManaged(labelSelector));
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        return client.resources(PipelineRun.class).inNamespace(ns).list(options).getItems()
                .stream().map(converter::toDto).toList();
    }

    /**
     * 集群级 list：**给启动扫描用** —— 找「带平台标签且还在 running」的 run。
     * 未实现会在接口默认实现里抛 {@code OPERATION_NOT_SUPPORTED}，本类覆写它。
     */
    @Override
    public List<PipelineRunDTO> listAll(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        options.setLabelSelector(withManaged(labelSelector));
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        return client.resources(PipelineRun.class).inAnyNamespace().list(options).getItems()
                .stream().map(converter::toDto).toList();
    }

    /**
     * 按名称读取 PipelineRun 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 查得的资源信息
     */
    @Override
    public PipelineRunDTO get(String namespace, String name) {
        PipelineRun pr = fetch(namespace, name);
        if (pr == null) {
            return null;
        }
        assertManaged(pr.getMetadata().getLabels(), name);
        return converter.toDto(pr);
    }

    /**
     * 删除指定的 PipelineRun 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    @Override
    public void delete(String namespace, String name) {
        // 先 get 再删 —— 必须确认它带平台标签。级联：删 PipelineRun 会带走 TaskRun 与 **Pod**
        PipelineRun pr = fetch(namespace, name);
        if (pr == null) {
            return;                                   // 幂等：已经没了就是成功
        }
        assertManaged(pr.getMetadata().getLabels(), name);
        client.resources(PipelineRun.class).inNamespace(namespace).withName(name).delete();
    }

    /**
     * 导出 YAML 格式的 PipelineRun 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String namespace, String name) {
        PipelineRun pr = fetch(namespace, name);
        if (pr == null) {
            return null;
        }
        assertManaged(pr.getMetadata().getLabels(), name);
        return Serialization.asYaml(pr);
    }

    /**
     * 创建。**接收画布、在这里渲染**成内联的 {@code pipelineSpec}（集群里不留 {@code Pipeline} 对象，
     * spec §3.2）并**打上平台标签**（{@link #managedLabels}）。
     *
     * <p>⚠️ 渲染放在这一步而不是 platform-api：那边不依赖 k8s-core/fabric8（spec §7 的改定块）。
     *
     * @param dto 用 {@code pipelineCanvasJson} 传平台自己的画布 JSON
     */
    @Override
    public PipelineRunDTO create(PipelineRunDTO dto) {
        if (!StringUtils.hasText(dto.getPipelineCanvasJson())) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "创建流水线运行必须带画布");
        }
        // 先离线校验任务与连接。渲染和凭据投影使用同一份任务绑定，校验失败时不创建集群资源。
        Map<String, String> encoded = new LinkedHashMap<>();
        PipelineRun pr = buildRun(dto, null, encoded);
        try {
            ensureCredsSecret(dto, encoded);
        } catch (KubernetesClientException e) {
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                    "创建凭据 Secret 失败：" + apiMessage(e));
        }

        // ② 准备共享工作区：首跑本次新建；重试则必须已存在（不存在 = 已过期，见 assertWorkspaceUsable）
        boolean workspaceCreated;
        try {
            workspaceCreated = ensureWorkspacePvc(dto.getWorkspacePvc(), dto.getNamespace(),
                    dto.getName(), dto.isReuseWorkspace());
        } catch (KubernetesClientException e) {
            cleanupFailedCreate(dto, false);
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                    "准备工作区 PVC 失败：" + apiMessage(e));
        } catch (RuntimeException e) {
            cleanupFailedCreate(dto, false);
            throw e;
        }

        // ③ 再建 PipelineRun
        // ⚠️ 带缓存卷的运行要**先确认那块卷可用**（见 ensureCachePvc）：先按「没有缓存卷」构造一份，
        //    确认真用到了缓存 workspace 才去碰集群里那块卷 —— 不用的运行连一次 GET 都不发。
        PipelineRun created;
        try {
            if (declaresCache(pr)) {
                // ⚠️ 先看**集群前提**：coschedule 不是 pipelineruns 时，一个 TaskRun 挂不了两块
                //    PVC workspace（Tekton 会直接判失败）—— 那时只能退化成空目录。
                //    这个事实由入口（controller）用 admin 凭据探好放进 dto，见 beforeCreate。
                // 只替换缓存卷的来源，不二次渲染任务和凭据，以免时间戳标签随等待时间变化。
                String cachePvc = dto.isCacheWorkspaceAllowed() ? ensureCachePvc(dto.getNamespace()) : null;
                bindCache(pr, cachePvc);
            }
            // 同上：一次运行就是一条新对象，重名要先报错而不是把旧运行改掉。
            created = client.resources(PipelineRun.class).inNamespace(dto.getNamespace())
                    .resource(pr).create();
        } catch (KubernetesClientException e) {
            cleanupFailedCreate(dto, workspaceCreated);
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                    "创建 PipelineRun 失败：" + apiMessage(e));
        } catch (RuntimeException e) {
            cleanupFailedCreate(dto, workspaceCreated);
            throw e;
        }
        return converter.toDto(created);
    }

    /**
     * 创建失败时的统一回收：**本次新建的工作区 PVC** + **凭据 Secret**。
     *
     * <p>⚠️ 凭据 Secret 里是可解的 git token / registry 认证；创建失败意味着它已经建好、
     * 却永远不会有 Pod 来用它。不回收就是每失败一次攒一份（2026-10-20 复审发现）。
     */
    void cleanupFailedCreate(PipelineRunDTO dto, boolean workspaceCreated) {
        if (workspaceCreated) {
            deleteWorkspacePvcQuietly(dto.getNamespace(), dto.getWorkspacePvc());
        }
        try {
            deleteCredsSecret(dto.getNamespace(), dto.getName());
        } catch (Exception e) {
            log.warn("回收凭据 Secret 失败（多留一会儿）：{}/{}",
                    dto.getNamespace(), dto.getName(), FailureDiagnostics.diagnostic(e));
        }
    }

    /** 创建失败时把集群拒绝原因转换为可进入流水线记录的提示，保留原操作的业务码。 */
    static String apiMessage(KubernetesClientException e) {
        log.warn("创建流水线资源失败，HTTP 状态={}", e.getCode(), FailureDiagnostics.diagnostic(e));
        return KubernetesRejection.from(e).message();
    }

    /**
     * 把画布渲染成一个可以交给集群的 {@code PipelineRun}。**纯构造、不碰 client**（所以可单测）。
     *
     * <p>⚠️ <b>隐式共享 workspace 必须在这里绑定</b>，只在 {@code PipelineSpec} 上声明是不够的：
     * Tekton 对**每个非 optional 的 pipeline workspace** 都要求 PipelineRun 给出绑定，
     * 缺了会报 {@code pipeline requires workspace with name "ws" be provided by pipelinerun} ——
     * 而创建本身会成功（webhook 只校验 PipelineRun 自己那份列表），随后 reconciler 把这条运行
     * 标成 Failed：Pod 不创建、没有日志。也就是说「跑得起来」的全部前提就在这一个 setter 上。
     *
     * <p>共享工作区绑的是**平台自建的具名 PVC**（名由 platform-api 定，见 {@code create}）而**不是
     * emptyDir**：Tekton 的 emptyDir workspace **不跨 TaskRun 共享**，而我们要的正是
     * 「git 克隆的源码给下游所有节点用」（spec §3.3）。用平台自建而不是 {@code volumeClaimTemplate}，
     * 是为了让运行删掉之后卷还在 —— 失败后才有「从断点继续」的余地。
     */
    PipelineRun buildRun(PipelineRunDTO dto) {
        return buildRun(dto, null);
    }

    /**
     * @param cachePvc 依赖缓存卷的 claim 名；{@code null} = 这个集群上不可用 →
     *                 缓存 workspace 退化成**本次运行自己的空目录**（能跑，只是不跨运行复用）
     */
    PipelineRun buildRun(PipelineRunDTO dto, String cachePvc) {
        return buildRun(dto, cachePvc, new LinkedHashMap<>());
    }

    /** 将凭据文件单独交给 Secret 创建流程，运行对象仅携带挂载路径。 */
    PipelineRun buildRun(PipelineRunDTO dto, String cachePvc, Map<String, String> encoded) {
        if (!StringUtils.hasText(dto.getWorkspacePvc())) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "创建运行必须带工作区 PVC 名（platform-pipeline-ws-<运行名>）");
        }
        // ⚠️ 带上本次运行的连接：镜像节点要靠连接的 endpoint 拼目标地址，
        //    解析不出连接它就**拒渲染**（宁可不出来，也不产出必然失败的脚本）。
        Map<String, PipelineConnectionRef> byId = runtimeConnections(dto.getConnections());
        // 将本次连接和重试锁定的源码版本一起传给画布渲染器，生成实际任务定义。
        PipelineSpec spec = canvasOps.render(dto.getPipelineCanvasJson(), byId, dto.getSourcePins());
        // 按渲染出的任务绑定收集凭据，文件内容写入独立映射，运行只引用所需路径。
        List<KeyToPath> files = credentialFiles(spec, byId, encoded);

        PipelineRun pr = new PipelineRun();
        // ⚠️ tekton-model 不初始化 metadata —— 不先 setMetadata 就 NPE
        pr.setMetadata(new ObjectMeta());
        pr.getMetadata().setName(dto.getName());
        pr.getMetadata().setNamespace(dto.getNamespace());
        pr.getMetadata().setLabels(managedLabels(dto.getLabels()));

        PipelineRunSpec runSpec = new PipelineRunSpec();
        runSpec.setPipelineSpec(spec);
        // 共享工作区使用指定 PVC，凭据工作区挂载本次 Secret，缓存卷不可用时使用临时目录。
        runSpec.setWorkspaces(bindWorkspaces(spec, dto.getName(), dto.getWorkspacePvc(), cachePvc, files));
        // ⚠️ 有意**不设** spec.timeouts —— 超时由平台判定（spec §4.2）。让 Tekton 自己超时
        // 会删掉 Pod，那批运行的日志必然丢失，与「日志进库」直接冲突。
        pr.setSpec(runSpec);
        return pr;
    }

    /** 只有显式匿名才允许没有用户名和密钥。地址预览引用不能直接用于执行。 */
    private static Map<String, PipelineConnectionRef> runtimeConnections(List<PipelineConnectionRef> connections) {
        Map<String, PipelineConnectionRef> byId = new LinkedHashMap<>();
        if (connections == null) {
            return byId;
        }
        for (PipelineConnectionRef ref : connections) {
            if (ref == null || !StringUtils.hasText(ref.id()) || !StringUtils.hasText(ref.host())) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "连接信息不完整");
            }
            if (!ref.anonymous() && (!StringUtils.hasText(ref.username()) || !StringUtils.hasText(ref.secret()))) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "连接凭据不完整，无法运行");
            }
            PipelineConnectionRef previous = byId.putIfAbsent(ref.id(), ref);
            if (previous != null && !previous.equals(ref)) {
                throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "同一连接出现了冲突的认证信息");
            }
        }
        return byId;
    }

    /** 从实际任务绑定收集需要的文件。重复使用同一连接只写一次，未使用的连接不进入 Secret。 */
    private static List<KeyToPath> credentialFiles(PipelineSpec spec, Map<String, PipelineConnectionRef> connections,
                                                    Map<String, String> encoded) {
        Set<String> required = new LinkedHashSet<>();
        collectCredentialPaths(spec.getTasks(), required);
        collectCredentialPaths(spec.getFinally(), required);
        List<KeyToPath> items = new ArrayList<>();
        for (PipelineConnectionRef connection : connections.values()) {
            for (PipelineCredentialFile file : PipelineCredentialFile.values()) {
                addCredentialFile(connection, file, required, encoded, items);
            }
        }
        if (!required.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "找不到任务所需的连接凭据");
        }
        return items;
    }

    /** 普通任务和收尾任务都可能需要凭据，不能漏掉任一阶段。 */
    private static void collectCredentialPaths(List<PipelineTask> tasks, Set<String> required) {
        if (tasks == null) {
            return;
        }
        tasks.stream().flatMap(task -> task.getWorkspaces().stream())
                .filter(binding -> PipelineRenderer.CREDS_WORKSPACE.equals(binding.getName()))
                .map(WorkspacePipelineTaskBinding::getSubPath)
                .forEach(required::add);
    }

    /** 以连接 ID 和用途分隔目录，避免同一主机的其他项目账号覆盖当前节点。 */
    private static void addCredentialFile(PipelineConnectionRef connection, PipelineCredentialFile file,
                                          Set<String> required, Map<String, String> encoded, List<KeyToPath> items) {
        String key = file.key(connection);
        if (!required.remove(key)) {
            return;
        }
        String content = switch (file) {
            case GIT -> "machine " + connection.host() + " login " + connection.username()
                    + " password " + connection.secret() + "\n";
            case REGISTRY -> dockerConfigJson(connection);
        };
        encoded.put(key, Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
        items.add(new KeyToPathBuilder().withKey(key).withPath(file.path(connection)).build());
    }

    /** 所有任务仍共用本次运行的 Secret 和回收机制，文件挂载范围由任务的 subPath 限制。 */
    private void ensureCredsSecret(PipelineRunDTO dto, Map<String, String> encoded) {
        if (encoded.isEmpty()) {
            return;
        }
        Secret secret = new SecretBuilder()
                .withNewMetadata()
                .withName(credsSecretName(dto.getName()))
                .withNamespace(dto.getNamespace())
                .withLabels(managedLabels(dto.getLabels()))
                .endMetadata()
                .withType("Opaque")
                .addToData(encoded)
                .build();
        client.secrets().inNamespace(dto.getNamespace()).resource(secret).createOrReplace();
    }

    /** 每个镜像连接只携带该账号的认证项，匿名仓库使用空配置。 */
    private static String dockerConfigJson(PipelineConnectionRef connection) {
        if (connection.anonymous()) {
            return Serialization.asJson(Map.of("auths", Map.of()));
        }
        String auth = Base64.getEncoder().encodeToString(
                (connection.username() + ":" + connection.secret()).getBytes(StandardCharsets.UTF_8));
        return Serialization.asJson(Map.of("auths", Map.of(connection.host(), Map.of("auth", auth))));
    }

    /**
     * endpoint → host（可能是 `https://gitlab.example.com`，也可能是裸的 `harbor.example.com`）。
     * <p>实现只有一份，在 {@link PipelineConnectionRef#hostOf} —— 镜像节点拼镜像地址时也要用同一套。
     */
    static String hostOf(String endpoint) {
        return PipelineConnectionRef.hostOf(endpoint);
    }

    /** 缓存不可用时保留首次绑定的 emptyDir，仅在取得 PVC 后替换来源。 */
    private static void bindCache(PipelineRun run, String cachePvc) {
        if (cachePvc == null) {
            return;
        }
        run.getSpec().getWorkspaces().stream()
                .filter(binding -> PipelineRenderer.CACHE_WORKSPACE.equals(binding.getName()))
                .forEach(binding -> bindCache(binding, cachePvc));
    }

    private static void bindCache(WorkspaceBinding binding, String cachePvc) {
        if (cachePvc == null) {
            binding.setEmptyDir(new EmptyDirVolumeSource());
            return;
        }
        PersistentVolumeClaimVolumeSource src = new PersistentVolumeClaimVolumeSource();
        src.setClaimName(cachePvc);
        binding.setEmptyDir(null);
        binding.setPersistentVolumeClaim(src);
    }

    /**
     * 给 spec 里声明的每个 workspace 配绑定 —— **一个都不能漏**（缺了 Tekton 直接拒绝）。
     *
     * <p>三种绑定：隐式共享的那个绑到**平台自建的具名 PVC**（成功即删、失败保留到 TTL）；
     * 凭据那个**绑到 k8s-server 刚建的 Secret** 上（凭据以文件形式挂进 Pod，绝不进 spec）；
     * 缓存那个绑到**长期保留的那块 PVC**（拿不到就退化成空目录）。
     */
    private static List<WorkspaceBinding> bindWorkspaces(PipelineSpec spec, String runName,
                                                         String workspacePvc, String cachePvc, List<KeyToPath> files) {
        if (spec.getWorkspaces() == null || spec.getWorkspaces().isEmpty()) {
            return List.of();
        }
        List<WorkspaceBinding> out = new ArrayList<>(spec.getWorkspaces().size());
        for (PipelineWorkspaceDeclaration decl : spec.getWorkspaces()) {
            WorkspaceBinding b = new WorkspaceBinding();
            b.setName(decl.getName());

            if (PipelineRenderer.CREDS_WORKSPACE.equals(decl.getName())) {
                SecretVolumeSource secret = new SecretVolumeSource();
                secret.setSecretName(credsSecretName(runName));
                secret.setItems(files);
                b.setSecret(secret);
                out.add(b);
                continue;
            }

            if (PipelineRenderer.CACHE_WORKSPACE.equals(decl.getName())) {
                bindCache(b, cachePvc);
                out.add(b);
                continue;
            }

            // 隐式共享 workspace：绑平台自建的具名 PVC（名字由 platform-api 定）。
            // ⚠️ 不能再用 volumeClaimTemplate —— Tekton 建的卷带 PipelineRun 的 ownerReference，
            //    运行一删卷就没了，「从断点继续」无从谈起。
            PersistentVolumeClaimVolumeSource ws = new PersistentVolumeClaimVolumeSource();
            ws.setClaimName(workspacePvc);
            b.setPersistentVolumeClaim(ws);
            out.add(b);
        }
        return out;
    }

    /**
     * 确保工作区 PVC 存在。返回 true = 本次新建（创建 PipelineRun 失败时要回收它）；
     * false = 已存在（重试路径），只刷新保留时间。
     *
     * <p>⚠️ {@code reuse=true} 而卷不存在 → **拒绝**，不新建空卷：那会让重试在一个空工作区上跑。
     */
    private boolean ensureWorkspacePvc(String claimName, String namespace, String runName, boolean reuse) {
        if (!StringUtils.hasText(claimName)) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "创建运行必须带工作区 PVC 名（platform-pipeline-ws-<运行名>）");
        }
        PersistentVolumeClaim existing = client.persistentVolumeClaims().inNamespace(namespace)
                .withName(claimName).get();
        assertWorkspaceUsable(existing, reuse, claimName);
        if (existing != null) {
            // 复用已有卷时延长保留期，返回值表示本次没有创建新卷。
            refreshWorkspaceRetention(namespace, claimName, existing);
            return false;
        }
        PersistentVolumeClaim pvc = new PersistentVolumeClaim();
        pvc.setMetadata(new ObjectMeta());
        pvc.getMetadata().setName(claimName);
        pvc.getMetadata().setNamespace(namespace);
        pvc.getMetadata().setLabels(Map.of(
                MANAGED_LABEL, MANAGED_VALUE,
                WORKSPACE_ROLE_LABEL, WORKSPACE_ROLE_VALUE,
                WORKSPACE_RUN_LABEL, runName));
        pvc.getMetadata().setAnnotations(Map.of(
                RETAIN_UNTIL_ANNOTATION, Instant.now().plus(workspaceRetention).toString()));
        VolumeResourceRequirements res = new VolumeResourceRequirements();
        res.setRequests(Map.of("storage", new Quantity(WORKSPACE_STORAGE)));
        PersistentVolumeClaimSpec spec = new PersistentVolumeClaimSpec();
        spec.setAccessModes(List.of("ReadWriteOnce"));
        spec.setResources(res);
        pvc.setSpec(spec);
        // 同上：工作区 PVC 的 claimName 由本次运行生成，存在即冲突，不能 apply 覆盖。
        client.persistentVolumeClaims().inNamespace(namespace).resource(pvc).create();
        return true;
    }

    /**
     * 沿用而卷不在 = 工作区已过期（保留窗口过了或被人清了）。**不能在这里补一块空的**：
     * 重试会「成功」但产物全缺 —— 这是最隐蔽的一种假成功。
     */
    static void assertWorkspaceUsable(PersistentVolumeClaim pvc, boolean reuse, String claimName) {
        if (reuse && pvc == null) {
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                    "工作区已过期或已被清理（" + claimName + "），这次运行不能从断点继续，请整条重跑");
        }
        if (pvc == null) {
            return;
        }
        if (!reuse || !isWorkspacePvc(pvc)) {
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                    "同名存储卷已存在，无法用作本次流水线工作区：" + claimName);
        }
        if (pvc.getMetadata().getDeletionTimestamp() != null) {
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                    "工作区正在清理，不能从断点继续，请重新运行整条流水线");
        }
    }

    /** 把保留时间推到「现在 + retention」—— 重试与失败归档都会调它。 */
    public void refreshWorkspaceRetention(String namespace, String claimName) {
        PersistentVolumeClaim pvc = client.persistentVolumeClaims().inNamespace(namespace)
                .withName(claimName).get();
        if (!isWorkspacePvc(pvc) || pvc.getMetadata().getDeletionTimestamp() != null) {
            return;
        }
        // 更新时再次比对刚读取的 UID，避免把保留期限写到同名新卷上。
        refreshWorkspaceRetention(namespace, claimName, pvc);
    }

    private void refreshWorkspaceRetention(String namespace, String claimName, PersistentVolumeClaim pvc) {
        client.persistentVolumeClaims().inNamespace(namespace).withName(claimName)
                .edit(p -> {
                    assertWorkspaceUsable(p, true, claimName);
                    if (!Objects.equals(pvc.getMetadata().getUid(), p.getMetadata().getUid())) {
                        throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                                "工作区已被替换，请重新运行整条流水线");
                    }
                    Map<String, String> ann = p.getMetadata().getAnnotations() == null
                            ? new HashMap<>() : new HashMap<>(p.getMetadata().getAnnotations());
                    ann.put(RETAIN_UNTIL_ANNOTATION, Instant.now().plus(workspaceRetention).toString());
                    p.getMetadata().setAnnotations(ann);
                    return p;
                });
    }

    /** 删工作区 PVC。**先校验标签**：名字撞上别人的卷时，宁可不删也不能误删。 */
    public void deleteWorkspacePvc(String namespace, String claimName) {
        PersistentVolumeClaim pvc = client.persistentVolumeClaims().inNamespace(namespace)
                .withName(claimName).get();
        if (pvc == null || pvc.getMetadata().getDeletionTimestamp() != null) {
            return;
        }
        if (!isWorkspacePvc(pvc)) {
            throw new CloudPlatformException(EnumResponseType.K8S_OPERATION_REJECTED,
                    "拒绝删除非平台工作区 PVC：" + claimName);
        }
        client.persistentVolumeClaims().inNamespace(namespace).withName(claimName)
                .lockResourceVersion(pvc.getMetadata().getResourceVersion()).delete();
    }

    private void deleteWorkspacePvcQuietly(String namespace, String claimName) {
        try {
            deleteWorkspacePvc(namespace, claimName);
        } catch (Exception e) {
            log.warn("回收刚创建的工作区 PVC 失败（交给 TTL）：{}/{}", namespace, claimName, FailureDiagnostics.diagnostic(e));
        }
    }

    /** 从运行对象的 ws 绑定里读出工作区 PVC 名（归档时删卷要用）。 */
    public String workspaceClaimName(String namespace, String runName) {
        PipelineRun pr = fetch(namespace, runName);
        return pr == null ? null : workspaceClaimNameOf(pr);
    }

    static String workspaceClaimNameOf(PipelineRun pr) {
        PipelineRunSpec spec = pr == null ? null : pr.getSpec();
        if (spec == null || spec.getWorkspaces() == null) {
            return null;
        }
        for (WorkspaceBinding b : spec.getWorkspaces()) {
            if (PipelineCanvasOperations.WORKSPACE.equals(b.getName())
                    && b.getPersistentVolumeClaim() != null) {
                return b.getPersistentVolumeClaim().getClaimName();
            }
        }
        return null;
    }

    static boolean isWorkspacePvc(PersistentVolumeClaim pvc) {
        return pvc != null && pvc.getMetadata() != null && pvc.getMetadata().getLabels() != null
                && WORKSPACE_ROLE_VALUE.equals(
                        pvc.getMetadata().getLabels().get(WORKSPACE_ROLE_LABEL));
    }

    /**
     * 更新 PipelineRun 资源。
     *
     * @return 更新操作的返回结果
     */
    @Override
    public PipelineRunDTO update(PipelineRunDTO resource) {
        // 流水线运行**不可编辑**（改了就不是同一次运行了）。要改就取消重跑。
        throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                "流水线运行不支持编辑 —— 取消后重新触发一次");
    }

    /**
     * 取消：**patch {@code spec.status}**，不是删对象 —— 删了历史就没了（spec §4.2）。
     *
     * <p>⚠️ 具体取值（v1 里是 {@code "Cancelled"} 还是要用别的）**见 spec §11 待实测** ——
     * 全量测试绿不了这一条，只能在真集群上验。
     */
    @Override
    public void cancel(String namespace, String name) {
        PipelineRun pr = fetch(namespace, name);
        if (pr == null) {
            return;
        }
        assertManaged(pr.getMetadata().getLabels(), name);
        client.resources(PipelineRun.class).inNamespace(namespace).withName(name)
                .edit(p -> {
                    p.getSpec().setStatus("Cancelled");
                    return p;
                });
    }

    /**
     * 删掉这次运行的凭据 Secret（{@link #credsSecretName}）。
     *
     * <p>⚠️ <b>它必须在归档之后、与运行对象同一处删</b>：Secret 里是 base64 的 git token /
     * registry 认证（可解），而集群里每跑一次就留一份 —— 此前没有任何东西回收它，
     * 真环境里攒了三个（2026-10-15）。
     *
     * <p>没引用过连接的运行**根本没有这个 Secret**，删不存在的对象按「已经达到目的」处理，
     * 不往外抛（否则每次没凭据的运行都会记一条没意义的告警）。
     */
    public void deleteCredsSecret(String namespace, String runName) {
        try {
            client.secrets().inNamespace(namespace).withName(credsSecretName(runName)).delete();
        } catch (KubernetesClientException e) {
            // 只容忍目标不存在的情况，其他错误原样抛出。
            if (e.getCode() != 404) {
                throw e;
            }
        }
    }

    /**
     * 子对象引用 → **画布节点 id**。
     *
     * <p>⚠️ Tekton 给子对象起的名字是 {@code <pipelineRun 名>-<pipelineTask 名>}，
     * 而画布节点 id 是 {@code pipelineTaskName} —— 两者差着一个运行名前缀。
     * 整个下游（日志行的键、{@code stepsJson} 的键、运行详情的 DAG 着色、前端传的过滤键）
     * 用的都是**节点 id**，所以这里必须取 {@code pipelineTaskName}。
     *
     * <p>⭐ 2026-10-16 用户报「节点日志只能在『全部』里看到」：根因就是这里取了 TaskRun 名 ——
     * 按节点 id 过滤一条都匹配不上（归档后连 DAG 也不着色了）。
     *
     * <p>缺 {@code pipelineTaskName}（理论上不会，Tekton 一定写）时退回对象名 ——
     * 总比让那个节点在界面上凭空消失好。
     */
    static String nodeNameOf(ChildStatusReference ref) {
        if (ref == null) {
            return null;
        }
        String task = ref.getPipelineTaskName();
        return task == null || task.isBlank() ? ref.getName() : task;
    }

    /**
     * 盯住一次运行，**终结时回调一次**，然后返回这条 watch（调用方负责关）。
     *
     * <p>⚠️ 按需 watch 的全部形态就在这里：只在有运行在跑时开一条，
     * 用 {@code fieldSelector} 只收这一个对象的事件（一条连接按住整个命名空间的事件是浪费）。
     * 运行结束 → 回调 → 调用方关掉它 → **空闲时零连接**（spec §4.1）。
     *
     * @param onTerminal 终结时调用**一次**（重复事件由调用方按台账去重）
     */
    public Watch watchUntilTerminal(String namespace, String runName, Runnable onTerminal) {
        return client.resources(PipelineRun.class).inNamespace(namespace)
                .withField("metadata.name", runName)
                .watch(new Watcher<PipelineRun>() {
                    @Override
                    public void eventReceived(Action action, PipelineRun item) {
                        if (item == null || action == Action.ERROR) {
                            return;
                        }
                        PipelineRunStatus st = item.getStatus();
                        String status = PipelineRunConverter.mapConditions(
                                st == null ? null : st.getConditions());
                        if (!"RUNNING".equals(status)) {
                            onTerminal.run();
                        }
                    }

                    @Override
                    public void onClose(WatcherException cause) {
                        // 断线不在这里处理：台账仍在，节拍器与启动扫描负责补
                        if (cause != null) {
                            log.debug("运行 watch 关闭（{}），异常类型={}", runName, cause.getClass().getSimpleName());
                        }
                    }
                });
    }

    /**
     * 一次终结的运行的**完整快照**：状态 + 每个节点的状态与日志。**抓完就能删对象了。**
     *
     * <p>⚠️ 它由 k8s-server 调（watch 是它开的，收到终结事件时集群对象、TaskRun、Pod 都还在）。
     * 快照**不出进程**：k8s-server 自己把它写进平台库（{@code PipelineArchiveService}，
     * 它本来就有 platform-data 与事务）—— 见那个类的 javadoc：这条改定让「免认证入站端点 +
     * 共享密钥 + ack/待补/重投」整条消失，入站攻击面归零。
     *
     * @param maxLogBytes 单步日志上限。**交给 API 侧截**（{@code limitBytes}）而不是全读进来再切 ——
     *                    一次构建的日志可以是几百 MB。代价是「有没有被截断」只能靠长度推断
     * @return 对象已经不在时返回 null（重投 / 他方已删）
     */
    public PipelineRunSnapshotDTO snapshot(String clusterId, String namespace, String runName, int maxLogBytes) {
        PipelineRun pr = fetch(namespace, runName);
        if (pr == null) {
            return null;
        }
        assertManaged(pr.getMetadata().getLabels(), runName);

        PipelineRunStatus st = pr.getStatus();
        String status = PipelineRunConverter.mapConditions(st == null ? null : st.getConditions());

        List<PipelineStepRefDTO> refs = steps(namespace, runName);
        List<PipelineRunSnapshotDTO.StepLog> steps = new ArrayList<>();
        for (PipelineStepRefDTO step : refs) {
            StringBuilder log = new StringBuilder();
            boolean truncated = false;
            int size = 0;
            if (step.podName() != null && !step.podName().isBlank()) {
                for (String container : step.containers()) {
                    // 每个容器独立限制读取量，某一容器日志取不到时仍保留同一步骤的其他日志。
                    String part = podLog(namespace, step.podName(), container, maxLogBytes);
                    log.append(part);
                    size += part.length();
                    // 日志请求按字节限量，这里用返回字符串的长度估计是否截断，多字节文本可能低于阈值。
                    truncated = truncated || part.length() >= maxLogBytes;
                }
            }
            // 把该步骤的日志和产物、提交版本一起归档，后续可按节点恢复运行信息。
            steps.add(new PipelineRunSnapshotDTO.StepLog(
                    step.nodeName(), step.status(), log.toString(), truncated, size, step.artifact(), step.gitCommit()));
        }

        // 在集群对象清理前同时保存运行状态、步骤结果和本次实际执行的 YAML。
        return new PipelineRunSnapshotDTO(
                clusterId, namespace, runName, status,
                // 「为什么失败」优先用失败那个节点的原话 —— 顶层那句 `Failed` 排障时等于没有信息
                failureReasonOf(refs, reasonOf(st)),
                st == null ? null : st.getStartTime(),
                st == null ? null : st.getCompletionTime(), steps,
                // 对象马上就会被删 —— 「当年跑的是什么」只有这一刻能抓下来
                Serialization.asYaml(pr));
    }

    /** 读一个容器的日志并**在 API 侧截断**（一次构建的日志可能是几百 MB，不能全读进内存）。 */
    private String podLog(String namespace, String podName, String container, int maxLogBytes) {
        try {
            String text = client.pods().inNamespace(namespace).withName(podName)
                    .inContainer(container)
                    .limitBytes(maxLogBytes)
                    .getLog();
            return text == null ? "" : text;
        } catch (Exception e) {
            // ⚠️ 竞态：抓到一半 Pod 没了 / 容器还没起来 —— 抓到多少算多少，**不整条丢**
            log.debug("抓运行日志失败（按已抓到的部分记）：{}/{}，异常类型={}", podName, container, e.getClass().getSimpleName());
            return "";
        }
    }

    private static String reasonOf(PipelineRunStatus st) {
        if (st == null || st.getConditions() == null) {
            return null;
        }
        return st.getConditions().stream()
                .filter(c -> "Succeeded".equals(c.getType()))
                .map(Condition::getReason)
                .findFirst().orElse(null);
    }

    /**
     * 运行「为什么是这个结果」—— **能拿到具体报错就用具体的**。
     *
     * <p>⚠️ PipelineRun 自己的 condition reason 是**统计口径**：失败时就是一句 {@code Failed}
     * （message 也只是 {@code Tasks Completed: 1 (Failed: 1, ...)}），排障时等于没有信息。
     * 真因写在**失败那个节点**的 TaskRun condition message 上，例如
     * {@code [User error] declared workspace "ws" is required but has not been bound}。
     * 而对象一归档就被删，所以这句话只有抓快照这一刻能拿到（2026-10-15 真跑撞到：
     * 用户在运行历史里只看到一句 Failed）。
     *
     * <p>⚠️ <b>只认「失败」那三个状态，不用反向条件</b>：{@code SKIPPED} 节点的 message 是
     * <b>跳过</b>的原因（{@code Parent Tasks had failed}），拿它当失败原因会把真因顶掉
     * （2026-10-16 加跳过节点时撞到 —— 原来的条件是「不是 SUCCEEDED / RUNNING」，正好把
     * SKIPPED 放了进来）。
     *
     * @param fallback Tekton 自己给的 reason（没有更具体的就用它，绝不编一个）
     */
    static String failureReasonOf(List<PipelineStepRefDTO> steps, String fallback) {
        if (steps == null) {
            return fallback;
        }
        return steps.stream()
                .filter(PipelineRunOperations::isFailure)
                .map(PipelineStepRefDTO::message)
                .filter(m -> m != null && !m.isBlank())
                .findFirst().orElse(fallback);
    }

    /** 这个节点是**失败**了吗（跳过的节点不算 —— 它的 message 说的是跳过原因）。 */
    private static boolean isFailure(PipelineStepRefDTO s) {
        return "FAILED".equals(s.status()) || "TIMEOUT".equals(s.status())
                || "CANCELLED".equals(s.status());
    }

    /** TaskRun 的 Succeeded condition 上的 message —— Tekton 把「为什么失败」写在这里。 */
    private static String messageOf(TaskRunStatus st) {
        if (st == null || st.getConditions() == null) {
            return null;
        }
        return st.getConditions().stream()
                .filter(c -> "Succeeded".equals(c.getType()))
                .map(Condition::getMessage)
                .filter(m -> m != null && !m.isBlank())
                .findFirst().orElse(null);
    }

    /**
     * 一条运行里每个节点在集群上的落点（Pod + 容器）。
     *
     * <p>⚠️ <b>「run → TaskRun → Pod → 容器」这套解析放在这里</b>，不放在 platform-api：
     * 那是 Tekton 的结构知识，而 platform-api 不依赖 k8s-core（spec §7 的改定块）。
     * 回的是**已经解析好的落点**，调用方拿着 podName + containers 去走既有的 Pod 日志通道。
     *
     * <p>⚠️ <b>跑过的节点 + 没跑的节点都要有</b>：Tekton 对跳过的 PipelineTask 不建 TaskRun，
     * 只照 {@code childReferences} 找的话，运行详情里那些节点连状态都没有 ——
     * 用户看到的是「画布上那个节点凭空不见了」（2026-10-16 补，见 {@link #appendSkipped}）。
     */
    public List<PipelineStepRefDTO> steps(String namespace, String runName) {
        PipelineRun pr = fetch(namespace, runName);
        if (pr == null) {
            return List.of();
        }
        assertManaged(pr.getMetadata().getLabels(), runName);

        PipelineRunStatus st = pr.getStatus();
        List<ChildStatusReference> refs = (st == null || st.getChildReferences() == null)
                ? List.of() : st.getChildReferences();

        List<PipelineStepRefDTO> out = new ArrayList<>();
        for (ChildStatusReference ref : refs) {
            String taskRunName = ref.getName();
            if (taskRunName == null || taskRunName.isBlank()) {
                continue;      // 没起子对象的节点（跳过的）不带名字，它们走下面的 appendSkipped
            }
            TaskRun tr = client.resources(TaskRun.class).inNamespace(namespace)
                    .withName(taskRunName).get();
            if (tr != null) {
                // ⚠️ 节点名取 **pipelineTaskName**（= 画布节点 id），不是 TaskRun 名 —— 见 nodeNameOf
                out.add(toStepRef(nodeNameOf(ref), tr));
            }
        }
        return appendSkipped(out, st == null ? List.of() : st.getSkippedTasks());
    }

    /**
     * 把**没跑起来**的节点补进来（Tekton 的 {@code status.skippedTasks[]}）。
     *
     * <p>两种情形：上游没成功被级联跳过、finally 节点的执行时机不满足。
     *
     * <p>⚠️ 真跑过的节点以 TaskRun 为准（同名就丢掉跳过那条）—— 同一个节点在界面上
     * 出现两次是最糟的形态。
     *
     * <p>**纯函数**（不碰 client），所以可单测。
     */
    static List<PipelineStepRefDTO> appendSkipped(List<PipelineStepRefDTO> refs,
                                                  List<SkippedTask> skipped) {
        List<PipelineStepRefDTO> out = new ArrayList<>(refs == null ? List.of() : refs);
        if (skipped == null || skipped.isEmpty()) {
            return out;
        }
        Set<String> seen = new HashSet<>();
        out.forEach(r -> seen.add(r.nodeName()));
        for (SkippedTask sk : skipped) {
            String name = sk == null ? null : sk.getName();
            if (name == null || name.isBlank() || !seen.add(name)) {
                continue;
            }
            out.add(toSkippedStepRef(sk));
        }
        return out;
    }

    /**
     * 跳过的节点 → 落点：**没有 TaskRun、没有 Pod**，只有 Tekton 给的跳过原因。
     * 于是抓日志那条路自然跳过它（{@code liveLogs} 按 podName 过滤）—— 它本来就没有日志。
     *
     * <p>**纯函数**（不碰 client），所以可单测。
     */
    static PipelineStepRefDTO toSkippedStepRef(SkippedTask sk) {
        return new PipelineStepRefDTO(sk.getName(), PipelineRunConverter.SKIPPED, null, List.of(),
                sk.getReason());
    }

    /**
     * TaskRun → 落点。**纯函数**（不碰 client），所以可单测。
     *
     * <p>节点名取 TaskRun 名：平台的 PipelineTask 名就是画布节点 id，Tekton 给子对象起名时
     * 用的是那个名字（可能带后缀），所以 {@code childReferences} 里的名字才是准的 ——
     * 这里直接用它。
     */
    static PipelineStepRefDTO toStepRef(String nodeName, TaskRun tr) {
        TaskRunStatus st = tr.getStatus();
        String status = PipelineRunConverter.mapConditions(st == null ? null : st.getConditions());
        String podName = st == null ? null : st.getPodName();
        List<String> containers = (st == null || st.getSteps() == null) ? List.of()
                : st.getSteps().stream()
                        .map(StepState::getContainer)
                        .filter(c -> c != null && !c.isBlank())
                        .toList();
        String image = null;
        String digest = null;
        PipelineGitCommit gitCommit = null;
        if ("SUCCEEDED".equals(status) && st != null && st.getResults() != null) {
            for (TaskRunResult result : st.getResults()) {
                if (result == null || result.getValue() == null) {
                    continue;
                }
                if (PipelineGitCommit.RESULT_NAME.equals(result.getName())) {
                    gitCommit = PipelineGitCommit.fromResult(result.getValue().getStringVal());
                }
                if ("image-ref".equals(result.getName())) {
                    image = result.getValue().getStringVal();
                }
                if ("image-digest".equals(result.getName())) {
                    digest = result.getValue().getStringVal();
                }
            }
        }
        return new PipelineStepRefDTO(nodeName, status, podName, containers, messageOf(st),
                PipelineImageArtifact.from(nodeName, image, digest), gitCommit);
    }

    private PipelineRun fetch(String namespace, String name) {
        return client.resources(PipelineRun.class).inNamespace(namespace).withName(name).get();
    }
}

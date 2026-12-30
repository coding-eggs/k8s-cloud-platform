package com.coding.platformapi.services;

import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.image.ImageMirroring;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.ImageListItemDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.components.ThanosRetention;
import com.coding.platformapi.components.ValueTemplate;
import com.coding.platformapi.components.install.ComponentInstallHandler;
import com.coding.platformapi.components.install.ComponentInstallHandler.Prepared;
import com.coding.platformapi.components.install.GatewayValues;
import com.coding.platformapi.components.install.GpuInstallHandler;
import com.coding.platformapi.components.install.InstallForm;
import com.coding.platformapi.components.install.InstallHistory;
import com.coding.platformapi.components.install.InstallTask;
import com.coding.platformapi.components.install.InstallTelemetry;
import com.coding.platformapi.components.install.InstallValues;
import com.coding.platformapi.components.install.LonghornInstallHandler;
import com.coding.platformapi.images.ImageRegistry;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.images.ImageSource;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.ComponentUninstallPreview;
import com.coding.platformapi.services.ComponentOperationGuard.Watch;
import com.coding.platformapi.services.ComponentUninstallService.Checked;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.coding.platformapi.components.install.InstallSupport.asString;
import static com.coding.platformapi.components.install.InstallSupport.firstNonBlank;
import static com.coding.platformapi.components.install.InstallSupport.joinNotes;
import static com.coding.platformapi.components.install.InstallSupport.readPath;
import static com.coding.platformapi.components.install.InstallSupport.requireSafeAddress;
import static com.coding.platformapi.components.install.InstallSupport.truncate;

/**
 * 组件安装、升级、复用与卸载的异步编排。
 *
 * <p><b>为什么异步</b>：helm 装一个栈可能几分钟，同步 HTTP 撑不住（网关常规读超时 120s）。
 * 操作记录先落 PENDING，虚拟线程执行，前端轮询。
 *
 * <p><b>事务边界</b>：普通安装使用单条插入。卸载和关联变更由独立的短事务比较操作版本并登记。
 * 入口不包事务，只有 PENDING 已经提交才投递，避免工作线程读不到记录。
 *
 * <p><b>成功判定</b>：helm 成功后会调用 {@link ClusterComponentService#refresh} 重探；
 * 页面上的"已装"以探测为准，不以 helm exit code 为准。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ComponentInstallService {

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";
    private static final String CANCELED = "CANCELED";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String PARTIAL = "PARTIAL";
    private static final String UNINSTALL_UNKNOWN = "卸载结果未知，请核对集群及 Helm 发布状态后再操作";

    /** 组件调用的读超时为 30 分钟，另给排队、前后置操作和记录结果留 5 分钟。 */
    private static final int STALE_MINUTES = 35;

    /** 网关放行 ListenerSet 的准入标签，保持现有调用方使用的常量。 */
    public static final Map<String, String> INGRESS_LISTENER_LABELS = GatewayValues.INGRESS_LISTENER_LABELS;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PlatformComponentOperationMapper mapper;
    private final K8sComponentClient client;
    private final ComponentRecipeCatalog recipes;
    private final ClusterService clusterService;
    private final ClusterComponentService components;
    /** 镜像来源：解析该集群的镜像仓库，并把 values 里的镜像改写到平台 Harbor */
    private final ImageRegistryService imageRegistry;
    private final ComponentAuthorization authorizationCheck;
    private final StorageClassService storageClasses;
    private final GpuInstallHandler gpuHandler;
    private final LonghornInstallHandler longhornHandler;
    private final InstallTelemetry telemetry;
    /** 每个配方编码对应一个处理器，单例之间不共享单次安装状态。 */
    private final Map<String, ComponentInstallHandler> installHandlers;
    private final ComponentOperationGuard guard;
    private final ComponentUninstallService uninstalls;

    private final ExecutorService executor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("component-install-", 0).inheritInheritableThreadLocals(false).factory());
    private Semaphore installSlots = new Semaphore(4);
    private boolean stopping;
    private int preparing;

    /** 配额只约束本实例的后台安装。同一集群同一组件的互斥仍由操作表的唯一键保证。 */
    @Value("${platform.components.install.max-concurrent:4}")
    void configureCapacity(int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("组件安装并发上限必须为正数");
        }
        installSlots = new Semaphore(limit);
    }

    /**
     * 核对集群与组件配置，建立安装操作记录。返回操作标识不代表安装已经完成。
     *
     * @param req 集群组件操作请求，未指定动作时按安装处理
     * @param operator 本次操作的发起人
     * @return 组件操作记录标识
     */
    public Long apply(ComponentApplyRequest req, String operator) {
        // 先核对配方、在途操作和动作范围，合法的 GPU 请求才会触发实时探测。
        InstallContext context = prepareContext(req, operator);
        if (context.action() == ComponentAction.REUSE) {
            // 复用外部 GPU 能力只保存成功记录，不检查 Helm 依赖或投递安装任务。
            return gpuHandler.recordReuse(req.getClusterId(), context.profile(), operator, context.preflight());
        }
        if (context.action() == ComponentAction.UNINSTALL) {
            // 卸载单独确认发布范围，不准备表单、仓库、存储桶、凭据或安装后联动。
            return submitUninstall(context);
        }
        // 在准备安装之前记录可并发卸载的依赖版本，入库时还要核对。
        Watch watch = guard.observe(req.getClusterId(), req.getComponentCode(), context.recipe(), false);
        // 按配方检查依赖，例如安装 OpenTelemetry Operator 前要求 cert-manager 可用。
        requireDependencies(req.getClusterId(), context.recipe());
        // 优先从最近一次成功记录恢复表单，否则使用最近一次尝试。
        InstallHistory history = loadInstallHistory(req);
        // 在分发表单前拦截非 Istio 组件携带的网关证书配置。
        if (!"istio".equals(req.getComponentCode()) && req.getIstioHttps() != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "只有 Istio 组件可以配置应用网关 HTTPS");
        }
        // 公共变量保留本次输入、历史值、画像默认值的选择顺序。
        InstallForm form = installForm(context, history);
        // 处理器按组件编码选取，表单校验仍先于升级归属检查。
        ComponentInstallHandler handler = installHandlers.get(req.getComponentCode());
        if (handler == null) {
            throw new IllegalStateException("缺少组件安装处理器：" + req.getComponentCode());
        }
        // 仅解析当前组件的表单，其他组件的专用字段不参与本次安装。
        Prepared prepared = handler.prepareInputs(form);
        // 升级资格仍在表单校验后检查，保留失败重试时的归属判定。
        validateUpgrade(context, history);

        // 选择可供重放的记录，优先取最近一次成功操作，没有时再取最近尝试。
        PlatformComponentOperation baseline = history.baseline();
        // 解析选定基线的发布快照，没有历史值时交给后续合并流程使用配方默认值。
        Map<String, Map<String, Object>> previous = InstallHistory.parseSnapshot(
                baseline == null ? null : baseline.getValuesSnapshot());
        // 组件在合并前检查版本、筛选可重放的策略或清理重试时取消的存储选择。
        InstallValues values = prepared.beforeMerge(form, new InstallValues(req.getEditableValues(), previous));
        // 依次合并配方默认值、历史值、本次可编辑项和平台固定值，后者优先。
        List<ReleaseSpec> merged = values.merge(context.recipe().releases());
        // 根据组件表单校验最终参数，Longhorn 用磁盘计划替换通用结果。
        List<ReleaseSpec> configured = prepared.configureReleases(form, values, merged);
        if (!prepared.storageChecked()) {
            // Harbor 已按实际 PVC 检查过存储类，其余组件只检查本次需要新建的卷。
            checkNewVolumeStorage(req.getClusterId(), configured, history, values.previous());
        }
        // 渲染只替换 values，先按主发布校验版本，避免错误版本触发 OTel 建桶。
        String targetVersion = resolveTargetVersion(configured, req.getTargetVersion());
        // OTel 的 afterStorage 可能创建存储桶，必须在产生外部写入和保存操作记录前取得名额。
        reserveInstallation();
        boolean submitted = false;
        try {
            // 取得安装名额后才执行存储准备，OTel 创建的桶信息需要参与后续渲染。
            prepared = prepared.afterStorage(form);

            // 补齐集群名称和跨组件变量，当前组件可在渲染时覆盖配方默认值。
            Map<String, String> variables = templateVariables(form);
            // 渲染后的值用于重试和表单回填，保留发布顺序、主版本和清单下发模式。
            List<ReleaseSpec> releases = prepared.resolveValues(configured, variables);
            // 编辑或重试未显式选择镜像来源时，保留已记录的选择。
            ImageSource imageSource = resolveImageSource(context, history);
            // 根据镜像来源和实际 Chart 解析仓库，自举时不依赖平台仓库。
            ImageRegistry registry = resolveRegistry(context, releases, imageSource);
            // GPU 根据预检生成执行策略，Harbor 迁移暂停只影响实际下发的副本数。
            List<ReleaseSpec> executionReleases = prepared.executionReleases(releases);
            // 校验 Thanos 保留期的格式和下限，避免压缩器因配置无效而无法启动。
            validateThanosRetention(releases);
            InstallPlan plan = new InstallPlan(releases, executionReleases, imageSource, registry, targetVersion);
            // 插入成功后才允许后台线程更新状态，避免异步任务先于记录提交。
            PlatformComponentOperation operation = savePendingOperation(context, history, prepared, plan, watch);
            // 投递成功后由工作线程释放名额，覆盖执行、记账和安装后的刷新。
            Long id = submitInstallTask(operation, context.action(), prepared, plan, watch);
            submitted = true;
            return id;
        } finally {
            finishPreparation(submitted);
        }
    }

    /**
     * 只读检查卸载范围，不分配任务名额或创建操作记录。
     *
     * @param query 已核对平台管理员身份的集群和组件
     * @return 固定发布、影响与确认版本，或阻断原因
     */
    public ComponentUninstallPreview uninstallPreflight(ComponentUninstallPreview.Query query) {
        return uninstalls.preview(query);
    }

    /** 提交时重新预检。只记录目标和来源版本，不把确认参数当成下一次安装表单。 */
    private Long submitUninstall(InstallContext context) {
        // 在创建任何操作记录前重新核对目标、归属、反向依赖、占用和资源版本。
        Checked checked = uninstalls.confirm(context.request(), context.recipe());
        ComponentUninstallPreview preview = checked.preview();
        String authorization = K8sServerGateway.currentAuthorization();
        reserveInstallation();
        boolean submitted = false;
        try {
            PlatformComponentOperation op = new PlatformComponentOperation();
            op.setClusterId(preview.clusterId());
            op.setComponentCode(preview.componentCode());
            op.setAction(ComponentAction.UNINSTALL.name());
            op.setProfile(context.profile());
            op.setOperator(context.operator());
            op.setFromVersion(checked.fromVersion());
            op.setReleaseNames(JSON.writeValueAsString(
                    preview.releases().stream().map(ComponentUninstallTarget::releaseName).toList()));
            // 在短事务内核对操作版本，提交后才将本次固定目标交给工作线程。
            insertPending(op, checked.watch());
            Long id = op.getId();
            // 仅传入已核实的范围，不捕获原始请求或其他组件表单。
            submitOperation(id, authorization, () -> runUninstall(id, authorization, checked));
            submitted = true;
            return id;
        } finally {
            finishPreparation(submitted);
        }
    }

    /** 只在登记准备中的请求时持锁，不串行执行表单处理和集群操作。 */
    private synchronized void reserveInstallation() {
        if (stopping || !installSlots.tryAcquire()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "组件安装繁忙，请稍后重试");
        }
        preparing++;
    }

    /** 准备、入库或投递失败由请求线程释放。已开始准备的最后一批操作投递完才关闭执行器。 */
    private synchronized void finishPreparation(boolean submitted) {
        if (!submitted) {
            installSlots.release();
        }
        preparing--;
        if (stopping && preparing == 0) {
            executor.shutdown();
        }
    }

    /** 停机后拒绝新安装，给已接收的任务留出记账时间，不强行打断已下发的 Helm 请求。 */
    @PreDestroy
    void shutdown() {
        synchronized (this) {
            stopping = true;
            if (preparing == 0) {
                executor.shutdown();
            }
        }
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("停机等待组件安装超时，未返回结果的操作由后续状态检查核对");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            log.warn("停机等待组件安装被中断");
        }
    }

    /** 先校验集群画像和配方，再排除进行中的操作。GPU 复用和安装共用一次预检。 */
    private InstallContext prepareContext(ComponentApplyRequest req, String operator) {
        // 先确认集群已配置画像，后续用它选择该集群适用的安装配方。
        String profile = clusterService.requireProfile(req.getClusterId());
        // 配方决定要部署哪些 release，以及需要哪些前置组件。
        ComponentRecipe recipe = recipes.recipeOf(req.getComponentCode(), profile);
        if (recipe == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该组件尚未支持安装（recipe 未配置）：" + req.getComponentCode());
        }
        // 提前拦截已在执行的操作，同时提交的请求仍由插入时的唯一约束兜底。
        if (mapper.countRunning(req.getClusterId(), req.getComponentCode()) > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该组件正在执行变更，请等待当前操作结束");
        }
        boolean gpu = GpuOperatorPolicy.CODE.equals(req.getComponentCode());
        // 按当前画像的同一份配方校验操作，拒绝后不进入预检或表单准备。
        ComponentAction action = resolveAction(req.getAction(), recipe);
        // GPU 复用和安装共用一次探测，其他组件不调用 GPU 接口。
        GpuOperatorPreflightDTO preflight = gpu ? gpuHandler.preflight(req.getClusterId(), action) : null;
        return new InstallContext(req, operator, profile, recipe, action, gpu, preflight);
    }

    /** 仅 API 请求缺省动作时按安装处理。未知编码与配方未声明的操作沿用同一业务错误。 */
    private static ComponentAction resolveAction(String code, ComponentRecipe recipe) {
        ComponentAction action = code == null ? ComponentAction.INSTALL : ComponentAction.fromCode(code);
        if (action == null || !recipe.supportedActions().contains(action)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该组件不支持此操作");
        }
        return action;
    }

    /** 仅检查配方声明的前置组件。无依赖时不读取集群组件状态。 */
    private void requireDependencies(String clusterId, ComponentRecipe recipe) {
        if (recipe.requires() == null || recipe.requires().isEmpty()) {
            return;
        }
        // 一次读取集群组件状态，再按配方声明的顺序检查依赖。
        Map<String, ComponentStatusDTO> states = components.status(clusterId).stream()
                .collect(Collectors.toMap(ComponentStatusDTO::getCode, row -> row));
        for (String dep : recipe.requires()) {
            // 同时检查运行状态和所需功能，遇到第一个不可用的依赖就返回具体原因。
            String reason = ClusterComponentService.reasonOf(states.get(dep), dep, dep);
            if (reason != null) {
                throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, "前置组件未就绪：" + reason);
            }
        }
    }

    /** 成功卸载划分安装周期。只从本轮尝试恢复表单，不使用卸载或外部复用的参数。 */
    private InstallHistory loadInstallHistory(ComponentApplyRequest req) {
        // 最新成功操作若为卸载，必须清空生效版本，不能继续向前查找安装记录。
        PlatformComponentOperation last = InstallHistory.installation(
                mapper.selectLatestSuccess(req.getClusterId(), req.getComponentCode()));
        // 首次安装失败后允许使用同一周期的计划，失败的卸载不会遮住它。
        PlatformComponentOperation baseline = last != null ? last : InstallHistory.installation(
                mapper.selectLatestAttempt(req.getClusterId(), req.getComponentCode()));
        // 从基线快照的 __platform 区域恢复表单参数，另保留成功记录供升级校验。
        return new InstallHistory(last, baseline, InstallHistory.platformInputsOf(baseline));
    }

    /** 任何配方都可引用远程写入地址，变量为空时由模板在实际引用处报错。 */
    private static InstallForm installForm(InstallContext context, InstallHistory history) {
        ComponentApplyRequest req = context.request();
        ComponentRecipe recipe = context.recipe();
        Map<String, Object> previous = history.platformInputs();
        // 所有组件都能引用远程写入地址，依次选用本次表单、历史快照和集群画像默认值。
        String receiveUrl = firstNonBlank(req.getThanosReceiveUrl(), asString(previous.get("thanosReceiveUrl")),
                recipe.thanosReceiveDefault());
        // 远程写入地址同时进入发布参数和表单快照，不能在地址中夹带认证信息。
        requireSafeAddress("Thanos Receive", receiveUrl);
        // 地址缺省仍登记为空变量，模板引用时沿用原来的空值校验。
        Map<String, String> variables = Map.of(ValueTemplate.THANOS_RECEIVE_URL,
                receiveUrl == null ? "" : receiveUrl.trim());
        return new InstallForm(req, context.operator(), recipe, context.action(), history, variables,
                context.preflight());
    }

    /** 平台曾尝试安装的组件即使尚未成功，也允许升级重试。 */
    private void validateUpgrade(InstallContext context, InstallHistory history) {
        ComponentApplyRequest req = context.request();
        // 编辑与升级都可能写入现有发布，兼容动作不能绕过平台归属检查。
        if ((context.action() == ComponentAction.UPGRADE || context.action() == ComponentAction.EDIT)
                && history.lastSuccess() == null
                && mapper.countAttempted(req.getClusterId(), req.getComponentCode()) == 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该组件不是平台安装的，平台不接管（只升级平台自己装的 release）");
        }
    }

    /** 只核对本次需要新建卷的 release，读取合并后的存储类，覆盖配方默认值和失败重试。 */
    private void checkNewVolumeStorage(String clusterId, List<ReleaseSpec> merged, InstallHistory history,
                                       Map<String, Map<String, Object>> previousValues) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (ReleaseSpec release : merged) {
            if (history.lastSuccess() != null && previousValues.containsKey(release.releaseName())) {
                continue;
            }
            // 按配方列出的可编辑路径，从合并结果中收集新卷实际使用的存储类。
            release.editableValues().keySet().stream()
                    .filter(key -> key.endsWith(".storageClassName") || key.endsWith(".storageClass"))
                    .map(key -> Objects.toString(readPath(release.contractValues(), key), ""))
                    .forEachOrdered(names::add);
        }
        if (!names.isEmpty()) {
            // 同一存储类只校验一次，已有卷不依赖当前存储类是否仍支持动态供应。
            storageClasses.requireProvisioning(clusterId, names, "配置组件存储");
        }
    }

    /** 先放入通用模板变量。Calico 和 Tekton 在各自的处理器中写入本次表单值。 */
    private Map<String, String> templateVariables(InstallForm form) {
        Map<String, String> variables = new LinkedHashMap<>();
        // 模板中的集群名来自实际集群记录，不能用请求中的集群标识直接替代。
        variables.put("cluster.name", clusterService.requireName(form.request().getClusterId()));
        variables.putAll(form.variables());
        variables.put("calico.podCidr", "");
        variables.put("calico.encapsulation", "");
        variables.put("tekton.profile", ComponentRecipeCatalog.DEFAULT_TEKTON_PROFILE);
        return variables;
    }

    /** 优先使用显式输入。自举组件及 Harbor 自身的镜像只能来自官方。 */
    private static ImageSource resolveImageSource(InstallContext context, InstallHistory history) {
        ComponentApplyRequest req = context.request();
        if ("harbor".equals(req.getComponentCode()) || context.recipe().releases().stream()
                .anyMatch(release -> ImageMirroring.officialOnlyChart(release.chartCode()))) {
            return ImageSource.OFFICIAL;
        }
        boolean recorded = history.platformInputs().get("imageSource") instanceof String;
        if ((recorded || context.gpu() || context.isLonghorn()) && history.baseline() != null
                && (req.getImageSource() == null || req.getImageSource().isBlank())) {
            return ImageSource.saved(history.platformInputs());
        }
        return ImageSource.of(req.getImageSource());
    }

    /** 镜像来源用于回填，实际使用的仓库还要满足本次发布的限制。 */
    private ImageRegistry resolveRegistry(InstallContext context, List<ReleaseSpec> releases, ImageSource imageSource) {
        ComponentApplyRequest req = context.request();
        // Harbor 和自举 chart 不依赖平台镜像仓库。显式指定平台来源时才做强校验。
        boolean officialOnlyChart = releases.stream().anyMatch(r -> ImageMirroring.officialOnlyChart(r.chartCode()));
        boolean officialOnly = officialOnlyChart || "harbor".equals(req.getComponentCode());
        if (!officialOnly && "PLATFORM".equalsIgnoreCase(req.getImageSource())) {
            // 显式选择平台来源时先校验可用性，不能静默改用官方镜像。
            imageRegistry.requirePlatform(req.getClusterId());
        }
        // 只有选用平台来源且允许使用镜像仓库时，才解析本集群的仓库地址和项目。
        return officialOnly || imageSource != ImageSource.PLATFORM
                ? ImageRegistry.OFFICIAL : imageRegistry.resolve(req.getClusterId());
    }

    /**
     * Thanos compactor 保留期的下限（raw ≥ 40h、5m ≥ 10d，见 {@link ThanosRetention}）。
     *
     * <p>违反时 Helm 安装是成功的，只有 compactor 容器启动即退出 —— 平台会记一条 SUCCESS，
     * 集群里却是个永远起不来的 StatefulSet，所以必须在落库/下发之前拒绝。
     */
    private static void validateThanosRetention(List<ReleaseSpec> releases) {
        for (ReleaseSpec r : releases) {
            // 模板已展开，按各发布实际生效的参数校验保留期。
            String problem = ThanosRetention.violation(r.contractValues());
            if (problem != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, problem);
            }
        }
    }

    /**
     * 目标版本只能是**组件本体**（recipe 里 {@code asPrimary()} 标记的 release）的版本。
     *
     * <p>多 release 组件（管理集群的 Prometheus = platform-kps + platform-thanos；
     * Istio = Gateway API + 5 个 Istio chart）里，随附 release 的版本不是组件的版本 ——
     * 放它进来会把操作记录写成"已升级到 0.47.2 / 1.6.2"，后续页面按这个版本比较，永远显示可升级。
     */
    private static String resolveTargetVersion(List<ReleaseSpec> releases, String requested) {
        String primary = ReleaseSpec.primaryChartVersion(releases);
        if (requested == null || requested.isBlank()) {
            return primary;
        }
        if (!primary.equals(requested)) {
            // 把主版本带进消息：存量记录可能记着历史错误版本（Istio 曾把 Gateway API 的 1.6.2 记成组件版本）
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "未知的目标版本：" + requested + "（当前组件版本 " + primary + "）");
        }
        return requested;
    }

    /** 仅将可回填的字段写入快照。插入成功后才允许异步任务更新这条记录。 */
    private PlatformComponentOperation savePendingOperation(InstallContext context, InstallHistory history,
                                                            Prepared prepared, InstallPlan plan, Watch watch) {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setClusterId(context.request().getClusterId());
        op.setComponentCode(context.request().getComponentCode());
        op.setAction(context.action().name());
        op.setProfile(context.profile());
        op.setFromVersion(history.lastSuccess() == null ? null : history.lastSuccess().getToVersion());
        op.setToVersion(plan.targetVersion());
        // 同一发布可能分两次引导，操作记录按首次出现顺序保存唯一的发布名。
        op.setReleaseNames(JSON.writeValueAsString(
                plan.snapshotReleases().stream().map(ReleaseSpec::releaseName).distinct().toList()));
        // 保存重试所需的参数，Istio 的 HTTPS 配置只记录域名和 Secret 名。
        Map<String, Object> snapshot = snapshotWithPlatformInputs(
                plan.snapshotReleases(), prepared, plan.imageSource());
        if (context.gpu()) {
            // GPU 表单另存本次安装前的探测结果，便于回看当时的节点条件。
            snapshot.put("__gpuPreflight", context.preflight());
        }
        op.setValuesSnapshot(JSON.writeValueAsString(snapshot));
        op.setOperator(context.operator());
        insertPending(op, watch);
        return op;
    }

    /** 普通安装保留单条写入，涉及卸载的操作使用集群行锁比较预检版本。 */
    private void insertPending(PlatformComponentOperation op, Watch watch) {
        op.setStatus(PENDING);
        op.setStartedAt(new Date());
        try {
            // 唯一约束负责拦截并发提交，插入失败时不会投递工作线程。
            int inserted = watch == null ? mapper.insert(op) : guard.insert(op, watch);
            if (inserted != 1 || op.getId() == null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "未能确认组件操作记录，操作未下发，请核对操作列表");
            }
        } catch (DuplicateKeyException e) {
            // 生成列 running_lock 的唯一键兜住了并发：两个请求都过了 countRunning 检查
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该组件正在执行变更，请等待当前操作结束");
        }
    }

    /** 快照按 release 存"最终 values"，下次升级时作为基线 */
    private static Map<String, Object> snapshotOf(List<ReleaseSpec> releases) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        for (ReleaseSpec r : releases) {
            snapshot.put(r.releaseName(), r.contractValues());
        }
        return snapshot;
    }

    /**
     * 按 release 保存安装参数，并单独保存平台表单配置。
     *
     * <p>平台字段放在 {@code __platform} 下，{@link InstallValues#merge} 仅按 release 名读取配置。
     * 重试或升级时可从这里恢复各组件表单，平台字段不会混入 Helm 参数。
     */
    private static Map<String, Object> snapshotWithPlatformInputs(List<ReleaseSpec> releases, Prepared prepared,
                                                                  ImageSource imageSource) {
        // 先按 release 保存最终参数，再把表单回填所需的额外信息单独放入 __platform。
        Map<String, Object> snapshot = snapshotOf(releases);
        Map<String, Object> platform = new LinkedHashMap<>();
        // 组件专项配置先写入原有平台字段，告警令牌和对象存储密钥不进入快照。
        prepared.writeSnapshot(platform);
        // 镜像来源每次都记：切回官方时表单要回填，排障时也要知道这次装的是哪边
        platform.put("imageSource", imageSource.name());
        if (!platform.isEmpty()) {
            snapshot.put("__platform", platform);
        }
        return snapshot;
    }

    /** 工作线程没有请求上下文，提交前取得发起人的身份，执行时只传递本次所需的配置。 */
    private Long submitInstallTask(PlatformComponentOperation operation, ComponentAction action,
                                   Prepared prepared, InstallPlan plan, Watch watch) {
        Long id = operation.getId();
        // 在请求线程取得发起人的凭据，工作线程用它复核权限并访问执行面。
        String authorization = K8sServerGateway.currentAuthorization();
        String clusterId = operation.getClusterId();
        String componentCode = operation.getComponentCode();
        List<ReleaseSpec> releases = plan.executionReleases();
        ImageRegistry registry = plan.registry();
        Runnable install = () -> {
            // 只复制实际下发的 release 列表，保持配方顺序和同名 release 的多次执行。
            InstallTask task = new InstallTask(id, clusterId, componentCode, action, List.copyOf(releases));
            // 发起人的授权和已准备的组件配置不参与任务摘要或快照序列化。
            run(authorization, task, prepared, registry, watch);
        };
        return submitOperation(id, authorization, install);
    }

    /** 在虚拟线程中委托发起人的身份，执行结束后由 runAs 恢复线程上下文。 */
    private Long submitOperation(Long id, String authorization, Runnable work) {
        try {
            executor.submit(() -> {
                try {
                    K8sServerGateway.runAs(authorization, work);
                } finally {
                    // 工作线程已结束才能复用名额，权限被收回和操作已中止也走这里。
                    installSlots.release();
                }
            });
        } catch (RuntimeException failure) {
            // 执行器未接收任务，补写终态后仍把原始异常交给调用方。
            failBeforeDispatch(id, failure);
            throw failure;
        }
        return id;
    }

    /**
     * 同一次提交共用的安装条件。请求可能包含证书和密码，不展开到日志。
     *
     * @param request 本次组件操作请求
     * @param operator 发起人
     * @param profile 目标集群画像
     * @param recipe 对应组件和集群画像的安装配方
     * @param action 本次操作，未指定时按安装处理
     * @param gpu 是否操作 GPU Operator
     * @param preflight 本次 GPU 预检结果，其他组件为空
     */
    private record InstallContext(ComponentApplyRequest request, String operator, String profile,
                                  ComponentRecipe recipe, ComponentAction action, boolean gpu,
                                  GpuOperatorPreflightDTO preflight) {
        boolean isLonghorn() {
            return "longhorn".equals(request.getComponentCode());
        }

        @Override
        public String toString() {
            return "InstallContext[profile=" + profile + "]";
        }
    }

    /**
     * 本次组件安装计划。GPU 策略转换和 Harbor 迁移暂停仅影响实际执行的参数。
     *
     * @param snapshotReleases 保留可编辑值的快照配置
     * @param executionReleases 本次交给执行面的配置
     * @param imageSource 用于下次表单回填的镜像来源
     * @param registry 本次执行使用的镜像仓库
     * @param targetVersion 主 release 的目标版本
     */
    private record InstallPlan(List<ReleaseSpec> snapshotReleases, List<ReleaseSpec> executionReleases,
                               ImageSource imageSource, ImageRegistry registry, String targetVersion) {
        @Override
        public String toString() {
            return "InstallPlan[imageSource=" + imageSource + "]";
        }
    }

    /**
     * 内置 chart 的镜像清单：上游地址 + 平台 Harbor 地址（未配置仓库时两者相同）。
     *
     * <p>数据来自 k8s-server（chart 文件在那边），这里只负责把该集群的镜像仓库传下去。
     */
    public List<ImageListItemDTO> imageList(String clusterId) {
        // 将集群的镜像仓库信息交给执行面，用于生成与上游镜像对应的平台镜像地址。
        ImageRegistry registry = imageRegistry.resolve(clusterId);
        return client.listImages(clusterId, registry.host(), registry.project());
    }

    /**
     * 获取当前平台镜像源的配置问题。
     *
     * @param clusterId 目标集群标识
     */
    public String platformImageIssue(String clusterId) {
        return imageRegistry.platformIssue(clusterId);
    }

    /**
     * 读取目标集群的平台镜像源。
     *
     * @param clusterId 目标集群标识
     */
    public ImageRegistryService.PlatformSource platformImageSource(String clusterId) {
        return imageRegistry.platformSource(clusterId);
    }

    /** 使用临时 Pod 检查 Longhorn 节点和数据盘。 */
    public LonghornPlan.Report longhornPreflight(LonghornPlan.Query query) {
        // 用同一处理器校验磁盘计划及镜像来源，再发起集群预检。
        return longhornHandler.preflight(query);
    }

    /**
     * 依次准备资源、下发整批 release，再按各组件的失败处理规则确定操作终态。
     *
     * @param authorization 发起人的授权凭据，供两次权限复核使用
     * @param task 本次异步组件操作
     * @param prepared 本次操作已解析的组件配置，不再读取请求表单
     * @param registry 下发时使用的镜像仓库
     * @param watch 安装关联的卸载检查，不涉及可卸载依赖时可为空
     */
    private void run(String authorization, InstallTask task, Prepared prepared, ImageRegistry registry, Watch watch) {
        // 管理员可能已中止排队中的任务，只有成功把待执行记录推进到运行中才能继续。
        if (!markRunning(task.id())) {
            return;
        }
        PlatformComponentOperation done;
        try {
            // Longhorn 的两次权限复核都额外要求平台管理员角色。
            boolean adminOnly = "longhorn".equals(task.componentCode());
            // 提交请求后权限可能发生变化，写入集群前先确认发起人仍有集群管理权限。
            authorizationCheck.checkBearer(authorization, adminOnly);

            // 登记后可能出现新的依赖变更，涉及可卸载前置时先复核再准备 Secret。
            guard.recheck(watch, task.id());
            // 组件在第一次复核后准备所需 Secret，某一步失败就停止整批安装。
            prepared.beforeInstall(task.releases());

            // 准备 Secret 期间令牌可能过期或权限被收回，提交整批 release 前再次复核。
            authorizationCheck.checkBearer(authorization, adminOnly);
            // 按配方顺序下发执行配置，保留镜像仓库、Calico 设置和各 release 的执行方式。
            List<ReleaseInstallSpecDTO> specs = toDtos(task.releases(), registry, prepared);
            // 只提交一次整批请求，执行面按配方顺序处理同名发布和分阶段引导。
            ComponentInstallResultDTO result = client.applyComponent(task.clusterId(), task.componentCode(),
                    task.action().name(), specs);
            if (!result.isSuccess()) {
                // 按执行面结果区分失败和取消，保留已完成和未执行的明细。
                PlatformComponentOperation stopped = executionResult(task.id(), result, null);
                // 写入终态和结束时间，跳过安装后联动及成功后的刷新。
                saveCompleted(stopped);
                return;
            }

            // 整批成功后才执行联动。由组件区分阻断失败、仅记日志和追加提示。
            String postInstallNote = prepared.afterInstall(task);
            // 汇总执行面消息、后置提示及各 release 的执行明细。
            done = executionResult(task.id(), result, postInstallNote);
            // GPU 探测结果追加到已有的执行摘要，探测失败仍保留安装结果。
            prepared.completeResult(done);
        } catch (ComponentAuthorization.Denied denied) {
            // 两次权限复核均在提交 release 之前，被拒时整批记为未执行。
            markCanceled(task, denied);
            return;
        } catch (Exception failure) {
            // 准备资源、下发组件或必须成功的联动步骤抛错时记录失败。
            markFailed(task.id(), failure);
            return;
        }
        // 成功后的记账独立于安装异常处理。中止或超时已先写入时不刷新，避免覆盖后续操作。
        if (saveCompleted(done)) {
            // 重新探测组件状态，探测失败仍会继续刷新集群能力。
            refreshComponentStatus(task.id(), task.clusterId());
            // 更新集群支持的 API 组和版本，刷新失败保留已记录的安装结果。
            refreshClusterCapability(task.id(), task.clusterId());
        }
    }

    /** 卸载没有安装前后的联动。以是否已下发为界区分拒绝和执行结果未知。 */
    private void runUninstall(Long id, String authorization, Checked checked) {
        if (!markRunning(id)) {
            return;
        }
        ComponentUninstallPreview preview = checked.preview();
        List<ReleaseInstallSpecDTO> specs;
        try {
            // 读取集群前先复核平台管理员身份，再检查依赖、画像和本次操作是否仍在执行。
            authorizationCheck.checkBearer(authorization, true);
            guard.recheck(checked.watch(), id);
            // 等待工作线程期间可能新增平台配置，重新检查后才能向执行面下发。
            installHandlers.get(preview.componentCode()).requireUnused(preview.clusterId());
            // 用服务端确认过的固定目标构造执行请求，不接受表单覆盖。
            specs = checked.specs();
            // 探测期间可能撤权，真正下发前再次核对。
            authorizationCheck.checkBearer(authorization, true);
        } catch (RuntimeException failure) {
            log.warn("组件卸载 {} 下发前复核未通过", id, FailureDiagnostics.diagnostic(failure));
            String reason = failure instanceof ComponentAuthorization.Denied denied ? denied.getMessage()
                    : FailureDiagnostics.businessMessage(failure, "暂时无法核实权限或依赖，请重新预检");
            PlatformComponentOperation canceled = new PlatformComponentOperation();
            canceled.setId(id);
            canceled.setStatus(CANCELED);
            canceled.setMessage(truncate("未执行卸载（" + reason + "）", 1000));
            canceled.setLogTail(preview.releases().stream().map(r -> r.releaseName() + "：未执行")
                    .collect(Collectors.joining("\n")));
            saveCompleted(canceled);
            return;
        }
        PlatformComponentOperation done;
        try {
            // 执行面再次核对资源版本和占用。提交只允许一次，不能因网络超时重放 Helm。
            ComponentInstallResultDTO result = client.applyComponent(preview.clusterId(), preview.componentCode(),
                    ComponentAction.UNINSTALL.name(), specs);
            // 回包必须覆盖原定发布并且顺序一致，才能据此确认实际卸载范围。
            done = uninstallResult(id, preview.releases(), result);
        } catch (RuntimeException failure) {
            log.warn("组件卸载 {} 无法确认执行结果", id, FailureDiagnostics.diagnostic(failure));
            done = unknownUninstall(id);
        }
        // 仅重试保存终态。部分完成、失败和结果未知时也可能已修改集群，须刷新现场状态。
        if (saveCompleted(done) && !CANCELED.equals(done.getStatus())) {
            refreshComponentStatus(id, preview.clusterId());
            refreshClusterCapability(id, preview.clusterId());
        }
    }

    /** 成功响应仍需逐项确认。结果未知优先于部分完成，清理警告保留成功状态和单项提示。 */
    static PlatformComponentOperation uninstallResult(Long id, List<ComponentUninstallTarget> targets,
                                                       ComponentInstallResultDTO result) {
        if (result == null || result.getReleases() == null || result.getReleases().size() != targets.size()
                || result.getReleases().stream().anyMatch(Objects::isNull)) {
            return unknownUninstall(id);
        }
        List<ReleaseStatusDTO> releases = result.getReleases();
        List<String> names = targets.stream().map(ComponentUninstallTarget::releaseName).toList();
        if (!names.equals(releases.stream().map(ReleaseStatusDTO::getReleaseName).toList())) {
            return unknownUninstall(id);
        }
        long successes = releases.stream().filter(r -> SUCCESS.equals(r.getStatus())).count();
        if (result.isSuccess() != (successes == releases.size())) {
            return unknownUninstall(id);
        }
        // 只有完整且可识别的明细才能进入终态判断，未知状态不允许被 SKIPPED 掩盖。
        PlatformComponentOperation done = executionResult(id, result, null);
        if (releases.stream().anyMatch(r -> !SUCCESS.equals(r.getStatus()) && !FAILED.equals(r.getStatus())
                && !"SKIPPED".equals(r.getStatus()))) {
            done.setStatus(UNKNOWN);
            // 执行面已给出核查说明时连同补偿提示一起保留，空响应才使用通用提示。
            if (done.getMessage() == null || done.getMessage().isBlank()) {
                done.setMessage(UNINSTALL_UNKNOWN);
            }
        } else if (!result.isSuccess() && successes > 0) {
            done.setStatus(PARTIAL);
            done.setMessage(truncate(joinNotes("仅部分发布已卸载，请核对明细后重新预检", result.getMessage()), 1000));
        }
        return done;
    }

    private static PlatformComponentOperation unknownUninstall(Long id) {
        PlatformComponentOperation done = new PlatformComponentOperation();
        done.setId(id);
        done.setStatus(UNKNOWN);
        done.setMessage(UNINSTALL_UNKNOWN);
        return done;
    }

    /** 只有当前任务抢占成功才下发。写入结果未知时尚未接触集群，允许结束本次操作。 */
    private boolean markRunning(Long id) {
        PlatformComponentOperation running = new PlatformComponentOperation();
        running.setId(id);
        running.setStatus(RUNNING);
        try {
            return mapper.updateById(running) == 1;
        } catch (RuntimeException failure) {
            failBeforeDispatch(id, failure);
            return false;
        }
    }

    /** 未下发的启动异常只暴露固定提示，避免数据库或执行器细节进入操作摘要。 */
    private void failBeforeDispatch(Long id, RuntimeException failure) {
        log.error("组件操作 {} 启动失败，未下发，异常类型 {}", id, failure.getClass().getSimpleName());
        PlatformComponentOperation failed = new PlatformComponentOperation();
        failed.setId(id);
        failed.setStatus(FAILED);
        failed.setMessage("组件任务启动失败，操作未下发，请稍后重试");
        saveCompleted(failed);
    }

    /** 保留每条发布的顺序与执行模式，只给目标 Chart 附加专用参数。 */
    private static List<ReleaseInstallSpecDTO> toDtos(
            List<ReleaseSpec> releases, ImageRegistry registry, Prepared prepared) {
        List<ReleaseInstallSpecDTO> out = new ArrayList<>();
        for (ReleaseSpec r : releases) {
            ReleaseInstallSpecDTO dto = new ReleaseInstallSpecDTO();
            dto.setReleaseName(r.releaseName());
            dto.setNamespace(r.namespace());
            dto.setChartCode(r.chartCode());
            dto.setChartVersion(r.chartVersion());
            // null = 普通 Helm release；SERVER_SIDE_APPLY = 渲染后直接落盘（超大 chart，见 ReleaseSpec）
            dto.setApplyMode(r.applyMode());
            // 组件的预检参数和一次性指令单独传递，不能混入 Helm values。
            prepared.configureSpec(dto);
            // Istio 网关先展开应用端口池，再过滤只用于网关监听的字段。
            dto.setValues("istio-gateway".equals(r.chartCode())
                    ? GatewayValues.forHelm(r.contractValues()) : r.contractValues());
            if (registry != null && registry.enabled()) {
                dto.setImageRegistryHost(registry.host());
                dto.setImageRegistryProject(registry.project());
            }
            out.add(dto);
        }
        return out;
    }

    /** 根据执行面返回的逐项结果组装终态，保留部分成功时已执行和未执行的明细。 */
    private static PlatformComponentOperation executionResult(Long id, ComponentInstallResultDTO result,
                                                              String postInstallNote) {
        PlatformComponentOperation done = new PlatformComponentOperation();
        done.setId(id);
        // 整批未成功时，有跳过且无失败的记为取消，其余记为失败。
        done.setStatus(operationStatus(result));
        // 将执行结果和后置步骤的警告合并为操作摘要，最多保留前 1000 个字符。
        done.setMessage(truncate(joinNotes(result.getMessage(), postInstallNote), 1000));
        // 逐个记录 release 的执行状态和消息，超长时保留最后 8192 个字符。
        done.setLogTail(tailOf(result));
        return done;
    }

    /** 保存终态只重试同一份结果，不重复下发。写入异常可能发生在数据库已经提交之后。 */
    private boolean saveCompleted(PlatformComponentOperation done) {
        done.setFinishedAt(new Date());
        try {
            return mapper.updateById(done) == 1;
        } catch (RuntimeException failure) {
            // 数据库异常可能包含执行摘要和参数，只记录操作标识、目标状态与异常类型。
            log.warn("组件操作 {} 保存 {} 结果失败，将重试记账，异常类型 {}",
                    done.getId(), done.getStatus(), failure.getClass().getSimpleName());
        }
        try {
            if (mapper.updateById(done) == 1) {
                return true;
            }
            // 重试未命中时核对第一次是否已经提交，不能把管理员中止当成成功。
            PlatformComponentOperation current = mapper.selectByPrimaryKey(done.getId());
            return current != null && done.getStatus().equals(current.getStatus());
        } catch (RuntimeException failure) {
            log.error("组件操作 {} 无法确认 {} 的保存结果，异常类型 {}",
                    done.getId(), done.getStatus(), failure.getClass().getSimpleName());
        }
        // 完整结果无法保存时只写简短提示，若终态已提交，条件更新将保留原结果。
        PlatformComponentOperation unknown = new PlatformComponentOperation();
        unknown.setId(done.getId());
        unknown.setStatus(UNKNOWN);
        unknown.setFinishedAt(done.getFinishedAt());
        unknown.setMessage(SUCCESS.equals(done.getStatus()) ? "集群执行成功，结果保存异常，请核对集群状态"
                : "组件操作结果保存异常，请核对集群状态");
        try {
            mapper.updateById(unknown);
        } catch (RuntimeException failure) {
            log.error("组件操作 {} 无法写入待核对状态，等待超时检查，异常类型 {}",
                    done.getId(), failure.getClass().getSimpleName());
        }
        return false;
    }

    /** 组件探测失败只记录警告，不能覆盖成功记录或阻止后续的集群能力刷新。 */
    private void refreshComponentStatus(Long id, String clusterId) {
        try {
            components.refresh(clusterId);
        } catch (Exception e) {
            log.warn("组件操作 {} 刷新探测失败", id, FailureDiagnostics.diagnostic(e));
        }
    }

    /** 更新 Gateway API、监控等能力的探测结果，刷新失败不影响本次安装结论。 */
    private void refreshClusterCapability(Long id, String clusterId) {
        try {
            clusterService.refreshCapabilityQuietly(clusterId);
        } catch (Exception e) {
            log.warn("组件操作 {} 刷新集群能力失败", id, FailureDiagnostics.diagnostic(e));
        }
    }

    /** API 侧复核被拒时尚未下发 release，保留拒绝原因及未执行清单。 */
    private void markCanceled(InstallTask task, ComponentAuthorization.Denied denied) {
        PlatformComponentOperation canceled = new PlatformComponentOperation();
        canceled.setId(task.id());
        canceled.setStatus(CANCELED);
        canceled.setMessage("未执行 Helm 操作（" + denied.getMessage() + "）");
        // 第二次复核前可能已经写入 Secret，未执行清单仅列出尚未提交的 release。
        canceled.setLogTail(task.releases().stream().map(r -> r.releaseName() + "：未执行")
                .collect(Collectors.joining("\n")));
        saveCompleted(canceled);
    }

    /** 操作记录可从轮询接口读取，只允许保存业务提示，不保存运行时异常原文。 */
    private void markFailed(Long id, Exception e) {
        log.warn("组件操作 {} 执行失败", id, FailureDiagnostics.diagnostic(e));
        PlatformComponentOperation failed = new PlatformComponentOperation();
        failed.setId(id);
        failed.setStatus(FAILED);
        String message = FailureDiagnostics.businessMessage(e, "组件操作失败，请核对组件及发布状态");
        failed.setMessage(truncate(message, 1000));
        saveCompleted(failed);
    }

    /** 未成功时仅有跳过且没有失败的批次记为取消，其余均按失败处理。 */
    private static String operationStatus(ComponentInstallResultDTO result) {
        if (result.isSuccess()) {
            return SUCCESS;
        }
        List<ReleaseStatusDTO> releases = result.getReleases();
        if (releases != null && releases.stream().anyMatch(r -> "SKIPPED".equals(r.getStatus()))
                && releases.stream().noneMatch(r -> "FAILED".equals(r.getStatus()))) {
            return CANCELED;
        }
        return FAILED;
    }

    /** 按原发布顺序拼接执行明细，保留末尾的失败原因和未执行项。 */
    private static String tailOf(ComponentInstallResultDTO result) {
        if (result.getReleases() == null) {
            return null;
        }
        String joined = result.getReleases().stream()
                .map(r -> r.getReleaseName() + "：" + switch (r.getStatus()) {
                    case "SUCCESS" -> "成功";
                    case "SKIPPED" -> "未执行";
                    case "FAILED" -> "失败";
                    case "UNKNOWN" -> "结果未知";
                    case null -> "状态未知";
                    default -> r.getStatus();
                }
                        + (r.getMessage() == null ? "" : " — " + r.getMessage()))
                .collect(Collectors.joining("\n"));
        return joined.length() <= 8192 ? joined : joined.substring(joined.length() - 8192);
    }

    /** 启动或读取操作列表时，释放长期没有结果的 PENDING / RUNNING 记录占用的锁。 */
    public int markStaleRunning() {
        List<PlatformComponentOperation> stale = mapper.selectStaleRunning(STALE_MINUTES);
        int marked = 0;
        for (PlatformComponentOperation op : stale) {
            PlatformComponentOperation upd = new PlatformComponentOperation();
            upd.setId(op.getId());
            // 超时只表示平台未收到执行结果，不能据此判定 Helm 已失败。
            upd.setStatus(UNKNOWN);
            upd.setMessage("超过 " + STALE_MINUTES + " 分钟未收到操作结果。请先检查 Helm 发布状态，确认没有进行中的操作后再重试。");
            upd.setFinishedAt(new Date());
            // 扫描到写回之间已结束的任务不计入清理数量。
            marked += mapper.updateById(upd);
        }
        return marked;
    }

    /** 按主键查询组件操作记录。 */
    public PlatformComponentOperation get(Long id) {
        return mapper.selectByPrimaryKey(id);
    }

    /**
     * 最近一次**成功**的操作。
     * ⚠️ 它查不到"正在跑的操作"—— 轮询走 {@link #get(Long)}，页面首屏用
     * {@link #latestByCluster(String)}（取每个组件 id 最大的那条，含进行中的）。
     */
    public PlatformComponentOperation latest(String clusterId, String componentCode) {
        return mapper.selectLatestSuccess(clusterId, componentCode);
    }

    /**
     * OTel 组件的采样率（上次成功快照的 {@code __platform.otel.samplingPercentage}）；
     * 没有记录 → 默认 10。waypoint/ingress 的 Telemetry 用它，保证应用与网格采样一致。
     */
    public int otelSamplingPercentage(String clusterId) {
        // 入口网关与 waypoint 共用最近一次成功的采样率。
        return telemetry.otelSamplingPercentage(clusterId);
    }

    /**
     * 管理员中止一条进行中的操作：只把平台侧记录置为终态 {@code CANCELED}，**不 kill helm 进程**。
     *
     * <p>worker 随进程重启消失或 Helm 已退出但调用未返回时，允许提前释放锁。
     * 必须先确认没有在途操作，因为下一次提交会尝试恢复 pending 的 release。
     */
    public void abandon(Long id, String operator) {
        PlatformComponentOperation op = mapper.selectByPrimaryKey(id);
        if (op == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "操作不存在：" + id);
        }
        if (!"PENDING".equals(op.getStatus()) && !"RUNNING".equals(op.getStatus())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该操作已结束（当前状态 " + op.getStatus() + "），无需中止");
        }
        PlatformComponentOperation upd = new PlatformComponentOperation();
        upd.setId(id);
        // 中止只释放平台侧并发锁，集群中已启动的 Helm 进程可能仍在运行。
        upd.setStatus(CANCELED);
        upd.setMessage("管理员中止" + (operator == null || operator.isBlank() ? "" : "（" + operator + "）")
                + "；仅释放平台侧并发锁。若 helm 被打断、release 停在 pending，下次安装会自动回滚收尾");
        upd.setFinishedAt(new Date());
        if (mapper.updateById(upd) != 1) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该操作已结束，请刷新后查看结果");
        }
    }

    /**
     * 查询集群最近的组件操作，并核对是否有超时记录。
     *
     * @param clusterId 目标集群标识
     */
    public List<PlatformComponentOperation> latestByCluster(String clusterId) {
        // 惰性标定：页面每次加载都会经过这里，比"只在启动时扫一次"更能兜住"重启时还没超时"的情况。
        markStaleRunning();
        return mapper.selectLatestPerComponent(clusterId);
    }
}

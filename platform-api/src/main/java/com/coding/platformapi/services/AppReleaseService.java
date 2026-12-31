package com.coding.platformapi.services;

import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppObjectStatusDTO;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.common.models.app.AppStatusRequestDTO;
import com.coding.common.models.app.AppStatusResultDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import com.coding.common.models.page.PageResult;
import com.coding.common.models.pipeline.PipelineImageArtifact;
import com.coding.platformapi.models.AppReleaseRequest.BuildArtifact;
import com.github.pagehelper.PageHelper;
import com.github.pagehelper.PageInfo;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppObjectNames;
import com.coding.platformapi.app.AppPending;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSettings;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.AppExecutionView;
import com.coding.platformapi.models.AppOverviewView;
import com.coding.platformapi.models.AppSettingsView;
import com.coding.platformapi.models.AppReleasePreviewView;
import com.coding.platformapi.models.AppReleaseView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 发布：预览、创建、列表/详情、概览、执行进度与续跑。
 *
 * <p>快照 = 线上服务 + 勾选服务的期望配置 − 勾选的待删除服务；未勾选的改动仍留在 desired 里继续算待发布。
 * 快照在创建那一刻定稿并存成字符串，之后再改 desired 不影响这次发布（执行器只读快照）。
 */
@Slf4j
@Service
public class AppReleaseService {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final JavaType OBJECT_LIST =
            JSON.getTypeFactory().constructCollectionType(List.class, AppObjectRefDTO.class);

    private final PlatformApplicationMapper apps;
    private final PlatformAppServiceMapper services;
    private final PlatformAppDependencyMapper dependencyRows;
    private final PlatformAppReleaseMapper releases;
    private final PlatformAppExecutionMapper executions;
    private final AppDependencyService dependencies;
    private final AppReleasePipeline pipeline;
    private final AppReleaseExecutor executor;
    private final ApplicationDeployCredentials credentials;
    private final AppExecutionLease leases;
    private final K8sAppClient client;
    private final AppImageUpdates imageUpdates;
    private final TransactionTemplate tx;
    private final AppFeatureGate featureGate;
    private final IngressPortService ingressPorts;
    private final AppCopyBindings copyBindings;
    private final ReleaseArtifactLookup artifactLookup;
    @Autowired
    private PipelineRunService runs;

    /**
     * 配置发布计划和执行入口。启动执行时在事务内锁定应用，复核计划所依据的版本，再写入发布和执行记录。
     * 启动事务失败时清除该次已保存的执行凭据。
     *
     * @param apps 锁定应用并维护应用状态和设置
     * @param services 读取和更新服务的期望配置
     * @param dependencyRows 读取生成快照所需的依赖清单
     * @param releases 保存并查询应用发布版本
     * @param executions 检查活动执行并写入本次执行记录
     * @param dependencies 判断依赖是否就绪或降级
     * @param pipeline 校验发布计划并构建渲染请求
     * @param executor 处理执行的继续与取消
     * @param credentials 保存或清理本次执行的凭据
     * @param leases 在创建执行时设置实例归属和租约期限
     * @param client 查询渲染结果、监听器和应用资源状态
     * @param imageUpdates 查询服务可用的镜像标签
     * @param transactionManager 管理启动发布时的数据库事务
     * @param featureGate 校验应用发布功能是否可用
     * @param ingressPorts 查询应用占用的入口端口
     * @param copyBindings 检查复制应用中尚未完成的资源绑定
     * @param artifactLookup 查找发布使用的制品信息
     */
    public AppReleaseService(PlatformApplicationMapper apps, PlatformAppServiceMapper services,
                             PlatformAppDependencyMapper dependencyRows, PlatformAppReleaseMapper releases,
                             PlatformAppExecutionMapper executions, AppDependencyService dependencies,
                             AppReleasePipeline pipeline, AppReleaseExecutor executor,
                             ApplicationDeployCredentials credentials, AppExecutionLease leases, K8sAppClient client,
                             AppImageUpdates imageUpdates, PlatformTransactionManager transactionManager,
                             AppFeatureGate featureGate, IngressPortService ingressPorts, AppCopyBindings copyBindings,
                             ReleaseArtifactLookup artifactLookup) {
        this.artifactLookup = artifactLookup;
        this.copyBindings = copyBindings;
        this.ingressPorts = ingressPorts;
        this.apps = apps;
        this.services = services;
        this.dependencyRows = dependencyRows;
        this.releases = releases;
        this.executions = executions;
        this.dependencies = dependencies;
        this.pipeline = pipeline;
        this.executor = executor;
        this.credentials = credentials;
        this.leases = leases;
        this.client = client;
        this.imageUpdates = imageUpdates;
        this.tx = new TransactionTemplate(transactionManager);
        this.featureGate = featureGate;
    }

    // ------------------------------------------------------------------ 预览

    /**
     * 预览本次选择的服务和应用设置变更。
     *
     * @param appId 应用标识
     * @param selectedKeys 本次选中的服务键和应用设置键，按首次出现的顺序去重
     * @param images 按服务键指定的镜像标签，可为空
     * @param tenantId 租户标识
     */
    public AppReleasePreviewView preview(String appId, List<String> selectedKeys, Map<String, String> images,
                                         String tenantId) {
        return preview(appId, selectedKeys, images, tenantId, null);
    }

    /**
     * 生成发布前的应用变更预览。
     *
     * @param appId 应用标识
     * @param selectedKeys 本次选中的服务键和应用设置键，按首次出现的顺序去重
     * @param images 按服务键指定的镜像标签，可为空
     * @param tenantId 租户标识
     * @param artifact 预览时参与发布计划计算的构建产物，可为空
     */
    public AppReleasePreviewView preview(String appId, List<String> selectedKeys, Map<String, String> images,
                                         String tenantId, BuildArtifact artifact) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        // 预览按正式发布的规则计算变更、补选项和错误，镜像覆盖仅用于本次预览。
        Plan plan = plan(app, selectedKeys, images, artifact == null ? List.of() : List.of(artifact), false);

        List<String> problems = new ArrayList<>(plan.errors);
        List<String> added = List.of();
        List<String> removed = List.of();
        // 未选中发布项时跳过功能检查，否则对比线上与计划快照区分阻断项和告警。
        AppFeatureGate.Report gate = plan.selected.isEmpty() ? null
                : featureGate.release(app, plan.live, plan.next, plan.selected);
        if (plan.errors.isEmpty() && plan.required.isEmpty() && !plan.selected.isEmpty()) {
            problems.addAll(gate.problems());
            // 把目标快照的渲染约束和引用问题一并纳入预检。
            problems.addAll(pipeline.problems(app, plan.next));
            // 只检查目标快照实际引用的依赖，未就绪的实例会阻止后续渲染。
            problems.addAll(dependencies.notReady(AppReleasePipeline.referencedDependencies(plan.next)));
            if (problems.isEmpty()) {
                try {
                    int nextNo = nextReleaseNo(app.getId());
                    // 用下一发布号和目标快照构造预览请求，渲染结果用于预估资源增删。
                    AppRenderResultDTO rendered = client.render(pipeline.buildRequest(app, nextNo, plan.next, true));
                    List<AppProblemDTO> renderProblems = rendered.getProblems() == null
                            ? List.of() : rendered.getProblems();
                    renderProblems.stream().filter(p -> "ERROR".equals(p.getSeverity()))
                            .forEach(p -> problems.add(p.getMessage()));
                    // 用线上发布记录保存的对象标识作为差异基线。
                    Set<String> before = objectIds(liveObjects(app));
                    // 从预览清单取相同格式的标识，双向比较得到新增和移除的资源。
                    Set<String> after = objectIds(rendered.getObjects());
                    added = after.stream().filter(x -> !before.contains(x)).toList();
                    removed = before.stream().filter(x -> !after.contains(x)).toList();
                } catch (RuntimeException e) {
                    // 预检仍以问题列表返回。保留业务校验原因，解析或连接异常只记录脱敏诊断。
                    log.warn("应用 {} 发布预检失败", app.getId(), FailureDiagnostics.diagnostic(e));
                    String message = FailureDiagnostics.businessMessage(e, "请核对应用配置和集群状态");
                    problems.add("发布预检失败：" + message);
                }
            }
        }
        List<AppReleasePreviewView.Change> changes = plan.changes.stream()
                .map(c -> toChange(c, plan)).toList();
        List<String> warnings = new ArrayList<>();
        for (String key : plan.selected) {
            Map<String, Object> d = plan.next.services().get(key);
            if (d != null) {
                AppServiceDesired.warnings(d).forEach(w -> warnings.add("服务 " + key + "：" + w));
            }
        }
        if (!plan.selected.isEmpty()) {
            // 引用的依赖处于降级状态时只补充告警，与未就绪的阻断项分开。
            warnings.addAll(dependencies.degraded(AppReleasePipeline.referencedDependencies(plan.next)));
            warnings.addAll(gate.warnings());
        }
        return new AppReleasePreviewView(changes,
                plan.changes.stream().map(AppPending.Change::key).toList(),
                plan.selected, plan.required, added, removed, problems, warnings, plan.commitMessages);
    }

    // ------------------------------------------------------------------ 创建

    /**
     * 创建发布 + 执行（同一事务）；返回执行 id。
     *
     * <p>事务内：校验线上发布号没变、写镜像 tag 覆盖、取代 INTERRUPTED、写发布与执行、记凭据、置 DEPLOYING。
     * 凭据在执行行插入之后、提交之前记下：worker 只能看到已提交的行，那时凭据一定在；回滚则一并忘掉。
     */
    public Long create(String appId, List<String> selectedKeys, Map<String, String> images, String note,
                       String operator, String tenantId) {
        return create(appId, selectedKeys, images, note, operator, tenantId, null);
    }

    /**
     * 创建应用发布记录。
     *
     * @param appId 应用标识
     * @param selectedKeys 本次选中的服务键和应用设置键，按首次出现的顺序去重
     * @param images 按服务键指定的镜像标签，可为空
     * @param note 本次发布的备注
     * @param operator 发起发布的用户标识
     * @param tenantId 租户标识
     * @param artifact 本次发布选用的构建产物，可为空
     */
    public Long create(String appId, List<String> selectedKeys, Map<String, String> images, String note,
                       String operator, String tenantId, BuildArtifact artifact) {
        return create(appId, selectedKeys, images, note, operator, tenantId,
                artifact == null ? List.of() : List.of(artifact), null);
    }

    /**
     * 自动部署只能替换已有服务的镜像。绑定执行号与发布在同一事务内，任何一项失败均回滚。
     *
     * @param liveReleaseNo 线上版本号
     * @param note 自动发布备注
     * @param bindExecution 在发布事务中绑定执行号的操作
     */
    record AutomaticRelease(int liveReleaseNo, String note, Consumer<Long> bindExecution) {}

    /** 根据自动部署请求创建应用发布。 */
    Long createAutomatic(String appId, String operator, String tenantId, List<BuildArtifact> artifacts,
                         AutomaticRelease automatic) {
        if (automatic == null || artifacts == null || artifacts.isEmpty() || artifacts.stream().anyMatch(Objects::isNull)) {
            throw error("请选择自动部署的构建产物和目标服务");
        }
        String runName = artifacts.getFirst().runName();
        Set<String> keys = new LinkedHashSet<>();
        for (BuildArtifact artifact : artifacts) {
            if (runName == null || runName.isBlank() || !runName.equals(artifact.runName())) {
                throw error("自动部署的所有产物必须来自同一次运行");
            }
            if (artifact.nodeName() == null || artifact.nodeName().isBlank()
                    || artifact.serviceKey() == null || artifact.serviceKey().isBlank()) {
                throw error("请选择自动部署的镜像节点和目标服务");
            }
            if (!keys.add(artifact.serviceKey())) {
                throw error("自动部署服务重复：" + artifact.serviceKey());
            }
        }
        return create(appId, List.copyOf(keys), Map.of(), automatic.note(),
                operator, tenantId, artifacts, automatic);
    }

    /**
     * 创建应用发布记录。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     */
    private Long create(String appId, List<String> selectedKeys, Map<String, String> images, String note,
                        String operator, String tenantId, List<BuildArtifact> artifacts, AutomaticRelease automatic) {
        if (note != null && note.length() > ReleaseNotes.SUPPLEMENT_MAX) {
            throw error("补充说明不能超过 " + ReleaseNotes.SUPPLEMENT_MAX + " 个字符");
        }
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        String authorization = automatic == null ? K8sServerGateway.currentAuthorization()
                : K8sServerGateway.delegatedAuthorization();
        if (authorization == null || authorization.isBlank()) {
            throw error("当前请求没有可用的凭据");
        }
        requireNoRunningExecution(app.getId());
        int plannedLive = app.getLiveReleaseNo() == null ? 0 : app.getLiveReleaseNo();
        if (automatic != null && plannedLive != automatic.liveReleaseNo()) {
            throw error("构建期间线上版本已变更，请核对后手动发布");
        }
        // 提交时重新读取台账计算计划。自动部署还要确认构建期间没有出现新的草稿改动。
        Plan plan = plan(app, selectedKeys, images, artifacts, automatic != null);
        if (plan.selected.isEmpty()) {
            throw error("请至少勾选一项改动");
        }
        if (!plan.required.isEmpty()) {
            throw error("以下服务需要一并勾选（引用了尚未发布的服务，或引用的依赖连接信息已修改）："
                    + String.join("、", plan.required));
        }
        List<String> problems = new ArrayList<>(plan.errors);
        if (problems.isEmpty()) {
            // 组件门禁：勾选且新开启的功能组件不可用 → 拦；回滚不走这里（止血不能被门禁挡住）
            problems.addAll(featureGate.release(app, plan.live, plan.next, plan.selected).problems());
        }
        if (problems.isEmpty()) {
            problems.addAll(pipeline.validate(app, plan.next));
        }
        if (!problems.isEmpty()) {
            throw error(String.join("；", problems));
        }

        String releaseNote = ReleaseNotes.compose(plan.commitMessages, note,
                automatic == null ? null : artifacts.getFirst().runName());
        return launch(app, authorization, plannedLive, plan.next.toJson(), "NORMAL", null, releaseNote, operator, () -> {
            for (PlatformAppService row : plan.overridden) {
                if (services.updateWithVersion(row) == 0) {
                    throw error("配置冲突：服务 " + row.getServiceKey() + " 已被他人修改，请刷新后重试");
                }
            }
            copyBindings.releasedServices(app.getId(), plan.selected);
        }, null, automatic);
    }

    /**
     * 写发布与执行的公共事务（创建与回滚共用）。
     *
     * <p>事务内：校验线上发布号没变、执行调用方的 {@code writes}（desired 的写入）、取代 INTERRUPTED、写发布与执行、
     * 记凭据、置 DEPLOYING。凭据在执行行插入之后、提交之前记下：worker 只能看到已提交的行，那时凭据一定在；
     * 回滚则一并忘掉。
     */
    Long launch(PlatformApplication app, String authorization, int plannedLive, String snapshotJson,
                        String type, Integer sourceNo, String note, String operator, Runnable writes) {
        return launch(app, authorization, plannedLive, snapshotJson, type, sourceNo, note, operator, writes, null);
    }

    /**
     * 本次发布的晋级来源和所选服务。
     *
     * @param sourceAppId 来源应用标识
     * @param key 用于查找已有晋级执行记录的键
     * @param services 选中的服务
     */
    record PromotionOrigin(String sourceAppId, String key, List<String> services) {}

    /** 根据发布计划准备执行参数并启动发布。 */
    Long launch(PlatformApplication app, String authorization, int plannedLive, String snapshotJson,
                String type, Integer sourceNo, String note, String operator, Runnable writes, PromotionOrigin origin) {
        return launch(app, authorization, plannedLive, snapshotJson, type, sourceNo, note, operator, writes, origin, null);
    }

    /** 根据发布计划准备执行参数并启动发布。 */
    private Long launch(PlatformApplication app, String authorization, int plannedLive, String snapshotJson,
                        String type, Integer sourceNo, String note, String operator, Runnable writes,
                        PromotionOrigin origin, AutomaticRelease automatic) {
        AtomicReference<Long> remembered = new AtomicReference<>();
        try {
            return tx.execute(status -> {
                // 计划基于的线上版本在这期间被别的发布推进了：快照会基于过期的线上服务，必须重来
                PlatformApplication fresh = apps.selectByIdForUpdate(app.getId());
                if (fresh == null || fresh.getDeletedAt() != null || "DELETING".equals(fresh.getStatus())
                        || !Objects.equals(app.getTenantId(), fresh.getTenantId())) {
                    throw new CloudPlatformException(EnumResponseType.APP_NOT_FOUND, "目标应用不存在或已删除");
                }
                if (origin != null) {
                    Long existing = releases.selectPromotionExecution(app.getId(), origin.key());
                    if (existing != null) {
                        return existing;
                    }
                    requireNoRunningExecution(app.getId());
                }
                int liveNow = fresh.getLiveReleaseNo() == null ? 0 : fresh.getLiveReleaseNo();
                if (liveNow != plannedLive) {
                    throw error("线上已变化，请刷新后重试");
                }
                if (automatic != null && executions.selectActiveByApp(app.getId()) != null) {
                    throw error("目标应用有进行中或已中断的发布，请先处理已有发布");
                }
                // 在发布事务内执行本次操作附带的写入，版本冲突时和发布记录一起回滚。
                writes.run();
                if (automatic == null) {
                    // 非自动发布可取代中断的执行，空出该应用的活动执行位置。
                    supersedeInterrupted(app.getId());
                }
                int releaseNo = nextReleaseNo(app.getId());

                PlatformAppRelease release = new PlatformAppRelease();
                release.setAppId(app.getId());
                release.setReleaseNo(releaseNo);
                release.setSnapshotJson(snapshotJson);
                release.setType(type);
                release.setSourceReleaseNo(sourceNo);
                if (origin != null) {
                    release.setSourceAppId(origin.sourceAppId());
                    release.setPromotionKey(origin.key());
                    release.setPromotionServices(JSON.writeValueAsString(origin.services()));
                }
                // 普通发布已分别限制了提交正文和补充说明的大小，合并后不再截成 512 字符。
                release.setNote(!"NORMAL".equals(type) && note != null && note.length() > ReleaseNotes.SUPPLEMENT_MAX
                        ? note.substring(0, ReleaseNotes.SUPPLEMENT_MAX) : note);
                release.setStatus("RENDERED");
                release.setCreatedBy(operator);
                release.setCreatedAt(new Date());
                PlatformAppExecution execution = new PlatformAppExecution();
                execution.setAppId(app.getId());
                execution.setReleaseNo(releaseNo);
                execution.setStatus("PENDING");
                execution.setStage("PRECHECK");
                execution.setStartedBy(operator);
                execution.setStartedAt(new Date());
                // 归属与租约一起写：本实例活着时别人不该来抢这条执行（见 AppExecutionLease）
                execution.setOwnerId(leases.instanceId());
                execution.setLeaseUntil(leases.nextLease(execution.getStartedAt()));
                try {
                    // 先保存本次发布的快照和来源，供执行各阶段按发布号读取。
                    releases.insert(release);
                    // 同一事务创建带实例租约的待执行记录，活动执行冲突时一并回滚。
                    executions.insert(execution);
                    // 将插入后取得的执行 ID 关联到当前请求的审计记录。
                    AuditTrail.execution(execution.getId());
                } catch (DuplicateKeyException e) {
                    throw error("该应用已有进行中的发布，或发布号冲突，请刷新后重试");
                }
                if (automatic != null) {
                    // 用新执行 ID 关联触发本次自动部署的任务。
                    automatic.bindExecution().accept(execution.getId());
                }
                // 按执行 ID 暂存授权信息，后续事务失败时用同一 ID 清除。
                credentials.rememberExecution(execution.getId(), authorization);
                remembered.set(execution.getId());
                PlatformApplication patch = new PlatformApplication();
                patch.setId(app.getId());
                patch.setStatus("DEPLOYING");
                patch.setUpdatedAt(new Date());
                apps.updateById(patch);
                return execution.getId();
            });
        } catch (RuntimeException e) {
            credentials.forgetExecution(remembered.get());   // 回滚了就不留凭据
            throw e;
        }
    }

    // ------------------------------------------------------------------ 回滚

    /**
     * 回滚 = 以历史快照为内容生成一条新发布（type=ROLLBACK），走与创建相同的执行路径；不倒回状态，也不改旧记录。
     *
     * 以源发布去除灰度配置后的快照为目标。回滚前校验依赖变更和实例删除情况，
     * 执行时再检查就绪状态并解析引用。
     *
     * <p>期望配置（desired）的处理：以「当前线上快照 vs 当前行」判断有没有未发布编辑——
     * <ul>
     *   <li>没有编辑的服务：desired 同步为旧快照；</li>
     *   <li>有编辑的服务（含已标待删除且仍在线上的）：保留，回滚后继续显示为待发布；</li>
     *   <li>旧快照有、当前没有行的服务（行被硬删）：按旧快照重建行；</li>
     *   <li>旧快照有、当前只剩「待删除且已不在线上」的残留行：复活（清待删除，desired 取旧快照）；</li>
     *   <li>旧快照里没有、当前线上有的服务：行不动，回滚后因线上不再有而显示为待发布的新增。</li>
     * </ul>
     * 要重建或复活的 key 若已被依赖占用，拒绝（同一应用内 key 唯一）。
     */
    public Long rollback(String appId, Integer sourceReleaseNo, String note, String operator, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        String authorization = K8sServerGateway.currentAuthorization();
        if (authorization == null || authorization.isBlank()) {
            throw error("当前请求没有可用的凭据");
        }
        PlatformAppRelease source = sourceReleaseNo == null ? null : releases.selectByNo(app.getId(), sourceReleaseNo);
        if (source == null) {
            throw error("发布不存在：" + sourceReleaseNo);
        }
        if (!"DEPLOYED".equals(source.getStatus())) {
            throw error("只能回滚到成功上线过的发布（发布 " + sourceReleaseNo + " 的状态是 " + source.getStatus() + "）");
        }
        int plannedLive = app.getLiveReleaseNo() == null ? 0 : app.getLiveReleaseNo();
        Integer maxNo = releases.selectMaxNo(app.getId());
        // 线上就是最新发布时回滚到它没有意义；有更新的（失败 / 中断）发布时，回到线上版本是合法的收尾
        if (plannedLive == sourceReleaseNo && (maxNo == null || maxNo == plannedLive)) {
            throw error("发布 " + sourceReleaseNo + " 已经是线上版本");
        }
        // 回滚也会创建新执行，先排除同一应用正在运行的发布。
        requireNoRunningExecution(app.getId());
        // 根据线上快照检查是否仍在灰度，未结束灰度时禁止回滚。
        requireNoCanary(liveSnapshot(app));
        // 回滚只还原 stable：灰度是一段进行中的操作，不随历史版本复活
        AppSnapshot target = AppCanary.strip(AppSnapshot.parse(source.getSnapshotJson()));
        if (target.services().isEmpty()) {
            throw error("发布 " + sourceReleaseNo + " 不含任何服务，无法回滚");
        }
        // 检查历史快照中的依赖与当前配置是否仍然匹配。
        List<String> problems = new ArrayList<>(changedDependencies(app, target));
        if (problems.isEmpty()) {
            // 依赖配置未发生冲突时，再检查引用的实例是否已删除。
            problems.addAll(deletedDependencies(target));
        }
        String prefix = "无法回滚到发布 " + sourceReleaseNo + "：";
        if (problems.isEmpty()) {
            try {
                // 按当前发布约束复核剥离灰度配置后的历史快照。
                problems.addAll(pipeline.validate(app, target));
            } catch (CloudPlatformException denied) {
                throw new CloudPlatformException(denied.getCode(), prefix + denied.getMessage(), denied);
            }
        }
        if (!problems.isEmpty()) {
            throw error(prefix + String.join("；", problems));
        }
        // 仅生成待同步的服务更新和补建清单，保留尚未发布的编辑。
        DesiredSync sync = syncDesired(app, target);
        // 应用设置与服务草稿分开处理，先读取本次回滚前的设置。
        Map<String, Object> settingsNow = AppSnapshot.parseMap(app.getSettingsJson());
        // 当前设置与线上一致且与回滚目标不同时，才需要写入历史设置。
        boolean syncSettings = AppPending.changedFields(liveSnapshot(app).app(), settingsNow).isEmpty()
                && !AppPending.changedFields(settingsNow, target.app()).isEmpty();
        // 以历史快照创建新发布，在同一事务内按版本同步应用设置和服务草稿。
        return launch(app, authorization, plannedLive, target.toJson(), "ROLLBACK", sourceReleaseNo, note, operator,
                () -> {
                    // 同步应用设置时携带原配置版本，将并发修改报告为冲突。
                    if (syncSettings && apps.updateSettings(app.getId(),
                            target.app().isEmpty() ? null : JSON.writeValueAsString(target.app()),
                            app.getSettingsVersion() == null ? 0 : app.getSettingsVersion(), new Date()) == 0) {
                        throw error("配置冲突：应用设置已被他人修改，请刷新后重试");
                    }
                    for (PlatformAppService row : sync.updates) {
                        if (services.updateWithVersion(row) == 0) {
                            throw error("配置冲突：服务 " + row.getServiceKey() + " 已被他人修改，请刷新后重试");
                        }
                    }
                    for (PlatformAppService row : sync.inserts) {
                        try {
                            services.insert(row);
                        } catch (DuplicateKeyException e) {
                            throw error("配置冲突：服务 " + row.getServiceKey() + " 已被他人创建，请刷新后重试");
                        }
                    }
                });
    }

    // ------------------------------------------------------------------ 下线

    /**
     * 下线 = 一条 type=OFFLINE、快照不含任何服务的发布，走与发布相同的执行路径（租约、凭据、可「继续」）。
     *
     * <p>执行器对它跳过渲染 / 应用 / 健康检查，直接清掉本应用台账里的全部对象（PVC 保留，重新上线后挂回同一个卷），
     * 成功后线上发布号指向这条下线记录 —— 线上快照为空，所有服务自然显示为待发布的新增；重新上线就是一次普通发布。
     * 服务配置、依赖与中间件实例都不动。快照保留线上那份依赖，只清空服务。
     */
    public Long offline(String appId, String note, String operator, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        String authorization = K8sServerGateway.currentAuthorization();
        if (authorization == null || authorization.isBlank()) {
            throw error("当前请求没有可用的凭据");
        }
        requireNoRunningExecution(app.getId());
        int plannedLive = app.getLiveReleaseNo() == null ? 0 : app.getLiveReleaseNo();
        if (plannedLive <= 0) {
            throw error("应用尚未上线，无需下线");
        }
        AppSnapshot live = liveSnapshot(app);
        if (live.services().isEmpty()) {
            throw error("应用已下线");
        }
        requireNoCanary(live);
        // 应用设置照留：重新上线时它不该显示成待发布改动
        String snapshot = new AppSnapshot(new LinkedHashMap<>(), live.dependencies(), live.app()).toJson();
        return launch(app, authorization, plannedLive, snapshot, AppReleaseExecutor.OFFLINE_TYPE, null, note, operator,
                () -> { });
    }

    /** PENDING / RUNNING 正在推进，拒绝；INTERRUPTED 在等用户点继续，新发布会取代它。 */
    private static void requireNoCanary(AppSnapshot live) {
        List<String> keys = AppCanary.activeKeys(live);
        if (!keys.isEmpty()) {
            throw error("有服务正在灰度（" + String.join("、", keys) + "），先全量或回退");
        }
    }

    void requireNoRunningExecution(String appId) {
        PlatformAppExecution running = executions.selectActiveByApp(appId);
        if (running != null && !"INTERRUPTED".equals(running.getStatus())) {
            throw error("该应用已有进行中的发布，请等它结束后再发布");
        }
    }

    /**
     * 快照服务引用到的依赖，在当前台账里必须还有同 key、同类型、同实例的行：
     * 被移除、或已改指向别的实例，都说明旧版本的连接信息不再是现在的依赖。
     */
    private List<String> changedDependencies(PlatformApplication app, AppSnapshot target) {
        Map<String, PlatformAppDependency> current = new HashMap<>();
        dependencyRows.selectByApp(app.getId()).forEach(d -> current.put(d.getDepKey(), d));
        List<String> out = new ArrayList<>();
        for (PlatformAppDependency old : AppReleasePipeline.referencedDependencies(target)) {
            PlatformAppDependency now = current.get(old.getDepKey());
            if (now == null) {
                out.add("依赖 " + old.getDepKey() + " 已被移除");
            } else if (!Objects.equals(now.getType(), old.getType())
                    || !Objects.equals(now.getInstanceId(), old.getInstanceId())) {
                out.add("依赖 " + old.getDepKey() + " 现在指向不同的实例或类型");
            }
        }
        return out;
    }

    /** 快照里被引用、实例已删除的中间件依赖，每条点名。未被任何服务引用的不挡。 */
    private List<String> deletedDependencies(AppSnapshot target) {
        List<String> out = new ArrayList<>();
        // 只查询回滚目标实际引用的依赖，已删除的实例会阻止回滚。
        Map<String, String> status = dependencies.statusOf(AppReleasePipeline.referencedDependencies(target));
        status.forEach((key, st) -> {
            if ("DELETED".equals(st)) {
                out.add("依赖 " + key + " 引用的实例已删除");
            }
        });
        return out;
    }

    /**
     * 同步期望配置时需要更新及新增的记录。
     *
     * @param updates 待更新的服务记录
     * @param inserts 待新增的服务记录
     */
    private record DesiredSync(List<PlatformAppService> updates, List<PlatformAppService> inserts) {
    }

    /**
     * 未发布编辑 = 与线上快照有差异、且与最新一次发布的快照也有差异。
     * desired 等于最新发布的配置，说明它是某次未成功（失败 / 中断 / 回滚失败）的发布留下的，不是用户另外的改动。
     * 待删除是用户意图，不是配置，只要仍在线上就算编辑。两处差异都用 {@link AppPending} 的同一套判定。
     */
    private Set<String> editedKeys(PlatformApplication app, AppSnapshot live, List<PlatformAppService> rows) {
        Set<String> vsLive = AppPending.compute(live.services(), rows).stream()
                .map(AppPending.Change::key).collect(Collectors.toCollection(LinkedHashSet::new));
        Integer maxNo = releases.selectMaxNo(app.getId());
        int liveNo = app.getLiveReleaseNo() == null ? 0 : app.getLiveReleaseNo();
        PlatformAppRelease latest = maxNo == null || maxNo == liveNo ? null : releases.selectByNo(app.getId(), maxNo);
        if (latest == null) {
            return vsLive;
        }
        // 再与最新一次发布的快照比较，排除失败发布遗留的配置差异。
        Set<String> vsLatest = AppPending.compute(AppSnapshot.parse(latest.getSnapshotJson()).services(), rows)
                .stream().map(AppPending.Change::key).collect(Collectors.toSet());
        Set<String> pendingDelete = rows.stream().filter(r -> Boolean.TRUE.equals(r.getPendingDelete()))
                .map(PlatformAppService::getServiceKey).collect(Collectors.toSet());
        vsLive.removeIf(k -> !pendingDelete.contains(k) && !vsLatest.contains(k));
        return vsLive;
    }

    /** 将发布配置同步到应用的期望状态。 */
    private DesiredSync syncDesired(PlatformApplication app, AppSnapshot target) {
        AppSnapshot live = liveSnapshot(app);
        List<PlatformAppService> rows = services.selectByApp(app.getId());
        Map<String, PlatformAppService> byKey = new HashMap<>();
        rows.forEach(r -> byKey.put(r.getServiceKey(), r));
        Set<String> edited = editedKeys(app, live, rows);
        Set<String> depKeys = dependencyRows.selectByApp(app.getId()).stream()
                .map(PlatformAppDependency::getDepKey).collect(Collectors.toSet());

        List<PlatformAppService> updates = new ArrayList<>();
        List<PlatformAppService> inserts = new ArrayList<>();
        Date now = new Date();
        for (Map.Entry<String, Map<String, Object>> e : target.services().entrySet()) {
            String key = e.getKey();
            String desiredJson = JSON.writeValueAsString(e.getValue());
            PlatformAppService row = byKey.get(key);
            // 已不在线上、但仍标记待删除的记录可以复用。恢复前按新增服务检查名称是否已被依赖占用。
            boolean leftover = row != null && Boolean.TRUE.equals(row.getPendingDelete())
                    && !live.services().containsKey(key);
            if ((row == null || leftover) && depKeys.contains(key)) {
                throw error("无法回滚：服务 " + key + " 的名字现在被依赖占用（同一应用内 key 唯一），请先处理该依赖");
            }
            if (row == null) {
                PlatformAppService fresh = new PlatformAppService();
                fresh.setAppId(app.getId());
                fresh.setServiceKey(key);
                fresh.setDesiredJson(desiredJson);
                fresh.setPendingDelete(false);
                fresh.setCreatedAt(now);
                fresh.setUpdatedAt(now);
                inserts.add(fresh);
                continue;
            }
            if (!leftover && edited.contains(key)) {
                continue;   // 有未发布编辑（含仍在线上的待删除）：保留
            }
            // 普通记录与目标相同就跳过，遗留的待删除记录仍需清除删除标记。
            if (!leftover && AppPending.changedFields(AppSnapshot.parseMap(row.getDesiredJson()),
                    e.getValue()).isEmpty()) {
                continue;   // 本就一致
            }
            PlatformAppService patch = new PlatformAppService();
            patch.setId(row.getId());
            patch.setServiceKey(key);
            patch.setVersion(row.getVersion());
            patch.setDesiredJson(desiredJson);
            patch.setPendingDelete(false);
            patch.setUpdatedAt(now);
            updates.add(patch);
        }
        return new DesiredSync(updates, inserts);
    }

    /** INTERRUPTED 在等用户点继续，新发布取代它；PENDING / RUNNING 正在推进，拒绝。条件更新，输了就拒绝。 */
    private void supersedeInterrupted(String appId) {
        PlatformAppExecution active = executions.selectActiveByApp(appId);
        if (active == null) {
            return;
        }
        if (!"INTERRUPTED".equals(active.getStatus())) {
            throw error("该应用已有进行中的发布，请等它结束后再发布");
        }
        if (executions.supersedeInterrupted(active.getId(), "被新发布取代", new Date()) == 0) {
            throw error("执行状态已变化，请刷新后重试");
        }
        // 只有成功取代中断执行后才清理其凭据，并把对应的旧发布标记为失败。
        credentials.forgetExecution(active.getId());
        PlatformAppRelease old = releases.selectByNo(appId, active.getReleaseNo());
        if (old != null) {
            PlatformAppRelease mark = new PlatformAppRelease();
            mark.setId(old.getId());
            mark.setStatus("FAILED");
            releases.updateById(mark);
        }
    }

    // ------------------------------------------------------------------ 读

    /**
     * 发布记录（按发布号倒序）。page/size 都给了才走 PageHelper 分页，否则全量；
     * {@code startPage} 必须紧贴 {@code selectByApp}（前面的归属校验也是查询，会把分页吃掉）。
     */
    public PageResult<AppReleaseView> list(String appId, String tenantId, Integer page, Integer size) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        boolean paged = page != null && size != null;
        if (paged) {
            PageHelper.startPage(page, size);
        }
        List<PlatformAppRelease> rows = releases.selectByApp(app.getId());
        long total = paged ? new PageInfo<>(rows).getTotal() : rows.size();
        return PageResult.of(rows.stream().map(r -> releaseView(app, r, false)).toList(), total);
    }

    /**
     * 查询应用发布记录。
     *
     * @param appId 应用标识
     * @param releaseNo 应用内的发布号，未指定或找不到对应记录时报告发布不存在
     * @param tenantId 租户标识
     */
    public AppReleaseView get(String appId, Integer releaseNo, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        PlatformAppRelease r = releaseNo == null ? null : releases.selectByNo(app.getId(), releaseNo);
        if (r == null) {
            throw error("发布不存在：" + releaseNo);
        }
        // 详情需要解析发布快照和对象清单，列表查询会省略这两项。
        return releaseView(app, r, true);
    }

    /**
     * 查找当前仍在执行的发布任务。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     */
    public AppExecutionView activeExecution(String appId, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        // 只转换该应用当前的活动执行，没有活动执行时不回退到历史记录。
        return executionView(executions.selectActiveByApp(app.getId()));
    }

    /** 归属校验在这里，executor.resume 自己不查租户。 */
    public void resume(Long executionId, String operator, String tenantId) {
        PlatformAppExecution execution = executionId == null ? null : executions.selectById(executionId);
        if (execution == null) {
            throw error("执行记录不存在");
        }
        AppGuard.require(apps, execution.getAppId(), tenantId);
        executor.resume(executionId, operator);
    }

    /** 取消正在进行的发布。归属校验在这里，executor.cancel 自己不查租户。 */
    public void cancel(String appId, String operator, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        executor.cancel(app.getId(), operator);
    }

    /**
     * 应用概览：服务现读状态、依赖、待发布与执行进度。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     */
    public AppOverviewView overview(String appId, String tenantId) {
        // 在读取发布记录和集群状态前核对应用的租户归属。
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        // 以当前线上发布的快照为基线，未上线的草稿不计入已部署服务。
        AppSnapshot live = liveSnapshot(app);
        // 读取服务草稿和待删除标记，后续与线上快照逐项比较。
        List<PlatformAppService> rows = services.selectByApp(app.getId());
        // 将依赖变更传入服务差异计算，服务配置未改也可能因引用的依赖变化而待发布。
        List<AppPending.Change> changes = AppPending.compute(live.services(), rows,
                AppPending.changedDependencies(live.dependencies(), dependencyRows.selectByApp(app.getId())));
        // 解析应用级草稿，与线上应用设置单独比较。
        Map<String, Object> settings = AppSnapshot.parseMap(app.getSettingsJson());
        List<String> pendingKeys = new ArrayList<>();
        if (!AppPending.changedFields(live.app(), settings).isEmpty()) {
            pendingKeys.add(AppSettings.KEY);
        }
        changes.forEach(c -> pendingKeys.add(c.key()));
        Map<String, AppPending.Change> byKey = changes.stream()
                .collect(Collectors.toMap(AppPending.Change::key, c -> c, (a, b) -> a));
        Map<String, Integer> nodePorts = new HashMap<>();
        Map<String, List<String>> podIssues = new HashMap<>();
        // 查询线上工作负载状态，同时按对象名回填实际 NodePort 和 Pod 异常信息。
        Map<String, String> states = liveStates(app, nodePorts, podIssues);
        // 只探测未标记删除的线上镜像，查询失败时省略新版本提示。
        Map<String, String> newTags = newTags(live, byKey, tenantId);
        // 合并已分配的网关端口与实际监听状态，集群查询失败时仍展示端口。
        Map<String, AppOverviewView.Ingress> ingress = ingressOf(app, live);

        List<AppOverviewView.ServiceRow> serviceRows = new ArrayList<>();
        for (PlatformAppService row : rows) {
            boolean deployed = live.services().containsKey(row.getServiceKey());
            if (Boolean.TRUE.equals(row.getPendingDelete()) && !deployed) {
                continue;
            }
            Map<String, Object> desired = AppSnapshot.parseMap(row.getDesiredJson());
            Map<String, Object> liveDesired = live.services().get(row.getServiceKey());
            AppPending.Change change = byKey.get(row.getServiceKey());
            String objectName = AppObjectNames.objectName(app.getSlug(), row.getServiceKey());
            // 已部署但缺少状态的服务显示 UNKNOWN，未上线的服务显示 NOT_RELEASED。
            String state = deployed ? states.getOrDefault(objectName, "UNKNOWN") : "NOT_RELEASED";
            // 草稿切换镜像仓库后，不再展示原仓库的新版本提示。
            String offered = liveDesired != null && Objects.equals(liveDesired.get("imageRepo"), desired.get("imageRepo"))
                    ? newTags.get(row.getServiceKey()) : null;
            int at = offered == null ? -1 : offered.indexOf('@');
            serviceRows.add(new AppOverviewView.ServiceRow(row.getServiceKey(), AppServiceDesired.kindOf(desired),
                    AppServiceDesired.image(desired),
                    liveDesired == null ? null : AppServiceDesired.image(liveDesired),
                    desired.get("replicas") instanceof Number n ? n.intValue() : null,
                    state, change == null ? null : change.type(), desired, row.getVersion(),
                    at < 0 ? offered : offered.substring(0, at), at < 0 ? null : offered, ingress.get(row.getServiceKey()),
                    deployed ? nodePorts.get(objectName) : null,
                    canaryRow(app, row.getServiceKey(), liveDesired, states),
                    deployed ? podIssues.getOrDefault(objectName, List.of()) : List.of()));
        }
        // 线上有、台账无行的孤儿服务（待删除）：照样列出来，才有地方勾选删除
        Set<String> rowKeys = rows.stream().map(PlatformAppService::getServiceKey).collect(Collectors.toSet());
        for (AppPending.Change c : changes) {
            if (!"DELETED".equals(c.type()) || rowKeys.contains(c.key())) {
                continue;
            }
            Map<String, Object> liveDesired = live.services().get(c.key());
            String objectName = AppObjectNames.objectName(app.getSlug(), c.key());
            serviceRows.add(new AppOverviewView.ServiceRow(c.key(), AppServiceDesired.kindOf(liveDesired),
                    AppServiceDesired.image(liveDesired), AppServiceDesired.image(liveDesired),
                    liveDesired.get("replicas") instanceof Number n ? n.intValue() : null,
                    states.getOrDefault(objectName, "UNKNOWN"), "DELETED", liveDesired, null, null, null,
                    ingress.get(c.key()), nodePorts.get(objectName), canaryRow(app, c.key(), liveDesired, states),
                    podIssues.getOrDefault(objectName, List.of())));
        }
        // 按依赖键汇总当前实例状态，供依赖列表关联。
        Map<String, String> depStatus = dependencies.statusOf(dependencyRows.selectByApp(app.getId()));
        // 组装依赖行时只取初始化日志尾部，并清理外部连接配置中的敏感字段。
        List<AppOverviewView.DependencyRow> depRows = dependencyRows.selectByApp(app.getId()).stream()
                .map(d -> new AppOverviewView.DependencyRow(d.getDepKey(), d.getType(), d.getOwnership(),
                        d.getInstanceId(), depStatus.get(d.getDepKey()), d.getInitStatus(),
                        AppDependencyService.tail(d.getInitLog()), AppSnapshot.scrubExternal(d.getExternalJson()),
                        dependencies.codeOf(d)))
                .toList();
        // 分别返回活动执行和最近一次执行，同时带上草稿、线上设置及编辑版本。
        return new AppOverviewView(app.getId(), app.getStatus(), app.getLiveReleaseNo(),
                serviceRows, depRows, pendingKeys,
                executionView(executions.selectActiveByApp(app.getId())),
                executionView(executions.selectLatestByApp(app.getId())),
                new AppSettingsView(settings, live.app(),
                        app.getSettingsVersion() == null ? 0 : app.getSettingsVersion()));
    }

    /**
     * 每个持有网关端口的服务 → 端口 + listener 状态。一个应用只查一次 ListenerSet（命名空间共用）；
     * 查不到（集群断开、CRD 缺失、还没下发）时状态为未知，端口照样显示。不让概览失败。
     */
    private Map<String, AppOverviewView.Ingress> ingressOf(PlatformApplication app, AppSnapshot live) {
        List<PlatformIngressPort> held = ingressPorts.activeOfApp(app.getId());
        if (held == null || held.isEmpty()) {
            return Map.of();
        }
        Map<String, IngressListenerSetStatusDTO.Listener> byName = new HashMap<>();
        try {
            // 同一命名空间的服务共享 ListenerSet，一次查询后按监听名称匹配。
            IngressListenerSetStatusDTO status = client.ingressListenerSetStatus(app.getClusterId(), app.getNamespace(),
                    IngressListenerSync.LISTENER_SET);
            if (status != null && status.getListeners() != null) {
                status.getListeners().forEach(l -> byName.put(l.getName(), l));
            }
        } catch (RuntimeException e) {
            log.debug("读取应用 {} 的 ListenerSet 状态失败", app.getId(), FailureDiagnostics.diagnostic(e));
        }
        Map<String, AppOverviewView.Ingress> out = new HashMap<>();
        for (PlatformIngressPort p : held) {
            // 用端口和协议还原监听名称，避免把其他服务的状态关联到当前入口。
            IngressListenerSetStatusDTO.Listener l =
                    byName.get(IngressListenerSync.sectionName(p.getPort(), p.getProtocol()));
            Map<String, Object> published = live.services().get(p.getServiceKey());
            boolean https = "HTTPS".equals(p.getProtocol());
            // HTTPS 端口仅预留或线上尚未切换到 HTTPS 时，入口仍显示待发布。
            if (IngressPortService.HTTPS_RESERVED.equals(p.getProtocol())
                    || (https && !"HTTPS".equals(AppServiceDesired.gatewayProtocol(published)))) {
                out.put(p.getServiceKey(), new AppOverviewView.Ingress(p.getPort(), "HTTPS", false, false,
                        "PendingRelease", "网关 HTTPS 端口已预留，待发布", null, null));
                continue;
            }
            // 已下发的 HTTPS 监听还需与平台配置匹配，匹配后才展示域名。
            boolean matches = https && l != null && matchesPlatformHttps(p, l);
            if (https && l != null && l.isProgrammed() && !matches) {
                out.put(p.getServiceKey(), new AppOverviewView.Ingress(p.getPort(), p.getProtocol(), false, false,
                        "ListenerMismatch", "HTTPS 监听与线上版本不一致，请检查发布进度和 ListenerSet", null, null));
                continue;
            }
            String prefix = https ? (String) published.get("gatewayPathPrefix") : null;
            out.put(p.getServiceKey(), new AppOverviewView.Ingress(p.getPort(), p.getProtocol(),
                    l == null ? null : l.isProgrammed(), l == null ? null : l.isConflicted(),
                    l == null ? null : l.getReason(), l == null ? null : l.getMessage(),
                    matches ? l.getHostname() : null, prefix));
        }
        return out;
    }

    /** 只有命中平台证书和域名的已生效监听才能显示为可访问。 */
    private static boolean matchesPlatformHttps(PlatformIngressPort port, IngressListenerSetStatusDTO.Listener listener) {
        return "HTTPS".equals(listener.getProtocol()) && Objects.equals(listener.getPort(), port.getPort())
                // k8s-server 仅在域名和证书引用都匹配当前 Istio 配置时返回 tlsSecret。
                && listener.getHostname() != null && !listener.getHostname().isBlank()
                && listener.getTlsSecret() != null && !listener.getTlsSecret().isBlank();
    }

    /**
     * 线上已发布服务的「新版本」。只探线上跑的镜像（线上 tag），待删除的不探。
     * 提示是锦上添花：任何失败都只丢提示，绝不让概览失败。
     */
    private Map<String, String> newTags(AppSnapshot live, Map<String, AppPending.Change> byKey, String tenantId) {
        try {
            Map<String, AppImageUpdates.Probe> probes = new LinkedHashMap<>();
            live.services().forEach((key, d) -> {
                AppPending.Change c = byKey.get(key);
                Object repo = d.get("imageRepo");
                Object tag = d.get("imageTag");
                if ((c == null || !"DELETED".equals(c.type())) && repo != null && tag != null) {
                    probes.put(key, new AppImageUpdates.Probe(String.valueOf(repo), String.valueOf(tag)));
                }
            });
            // 按租户批量查询线上标签的新版本，空结果与查询异常都不产生提示。
            Map<String, String> out = imageUpdates.newTags(probes, tenantId);
            return out == null ? Map.of() : out;
        } catch (RuntimeException e) {
            log.warn("新版本提示查询失败（忽略）", FailureDiagnostics.diagnostic(e));
            return Map.of();
        }
    }

    // ------------------------------------------------------------------ 计划

    /**
     * 汇总下一版应用快照、所选服务、依赖和发布前检查结果。
     *
     * @param next 下一版应用快照
     * @param changes 变更明细
     * @param selected 已选服务
     * @param required 必须一并发布的服务
     * @param errors 发布前检查错误
     * @param overridden 被覆盖的服务记录
     * @param desiredByKey 按服务键组织的期望配置
     * @param live 线上快照
     * @param commitMessages 关联提交信息
     */
    private record Plan(AppSnapshot next, List<AppPending.Change> changes, List<String> selected,
                        List<String> required, List<String> errors, List<PlatformAppService> overridden,
                        Map<String, Map<String, Object>> desiredByKey, AppSnapshot live,
                        List<AppReleasePreviewView.CommitMessage> commitMessages) {
    }

    /** 触发前核对线上版本与仓库，真正发布时用同一份计划读取的行再校验一次。 */
    int checkAutomaticTargets(PlatformApplication app, Map<String, String> repositories) {
        if (repositories == null || repositories.isEmpty()) {
            throw error("请选择自动部署的目标服务");
        }
        if (executions.selectActiveByApp(app.getId()) != null || "DELETING".equals(app.getStatus())) {
            throw error("目标应用正在删除或已有未结束的发布");
        }
        AppSnapshot live = liveSnapshot(app);
        // 先找出相对线上已变化的依赖，自动部署还需检查目标服务是否引用这些依赖。
        Set<String> changedDeps = AppPending.changedDependencies(live.dependencies(), dependencyRows.selectByApp(app.getId()));
        Map<String, PlatformAppService> stored = new HashMap<>();
        services.selectByApp(app.getId()).forEach(row -> stored.put(row.getServiceKey(), row));
        repositories.forEach((key, repository) -> {
            if (key == null || key.isBlank()) {
                throw error("请选择自动部署的目标服务");
            }
            checkCleanTarget(live, stored.get(key), key, changedDeps);
            if (repository == null || !repository.equals(live.services().get(key).get("imageRepo"))) {
                throw error("目标服务 " + key + " 的镜像仓库与镜像节点不一致");
            }
        });
        return app.getLiveReleaseNo();
    }

    /** 自动部署在触发和创建发布时都要确认服务已上线、未灰度且没有待发布改动。 */
    private static void checkCleanTarget(AppSnapshot live, PlatformAppService row, String key, Set<String> changedDeps) {
        Map<String, Object> deployed = live.services().get(key);
        // 只比较目标服务的线上配置和原始草稿，同时计入该服务所用外部依赖的变化。
        if (row == null || deployed == null || AppCanary.of(deployed) != null
                || !AppPending.compute(Map.of(key, deployed), List.of(row), changedDeps).isEmpty()) {
            throw error("自动部署要求目标服务 " + key + " 已上线、无待发布改动且未处于灰度中");
        }
    }

    /** 一次运行只读一次归档。按节点找镜像，按目标服务保留各自的来源和摘要。 */
    private Map<String, Map<String, Object>> applyArtifacts(PlatformApplication app, List<BuildArtifact> artifacts,
            List<String> selected, Map<String, PlatformAppService> stored, Map<String, String> tags, boolean automatic,
            ReleaseNotes notes) {
        if (artifacts.isEmpty()) {
            return Map.of();
        }
        for (BuildArtifact artifact : artifacts) {
            if (artifact.serviceKey() == null || !selected.contains(artifact.serviceKey())) {
                throw error("请勾选产物对应的目标服务");
            }
        }
        // 手工发布最多选择一个产物，自动部署已核对所有产物来自同一次运行，因此只读取一次归档。
        PlatformPipelineRun run = runs.get(artifacts.getFirst().runName());
        // 只有成功且带有制品的运行才可能用于发布，还要核对它与应用的归属。
        if (!"SUCCEEDED".equals(run.getStatus()) || run.getArtifactsJson() == null
                || !Objects.equals(app.getTenantId(), run.getTenantId())
                || !Objects.equals(app.getClusterId(), run.getClusterId())
                || !Objects.equals(app.getNamespace(), run.getNamespace())) {
            throw error("运行归属不匹配或没有可发布产物");
        }
        Map<String, PipelineImageArtifact> byNode = new HashMap<>();
        // 按构建节点定位镜像，归档中同名节点沿用首条非空记录。
        for (PipelineImageArtifact image : JSON.readValue(run.getArtifactsJson(), PipelineImageArtifact[].class)) {
            if (image != null) {
                byNode.putIfAbsent(image.nodeName(), image);
            }
        }
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("runName", run.getRunName());
        source.put("pipelineId", run.getPipelineId());
        Map<String, Map<String, Object>> sources = new HashMap<>();
        for (BuildArtifact artifact : artifacts) {
            String key = artifact.serviceKey();
            String prefix = automatic ? "服务 " + key + "：" : "";
            PipelineImageArtifact image = byNode.get(artifact.nodeName());
            if (image == null) {
                throw error(prefix + "产物不存在");
            }
            // 按归档时的规则验证镜像和摘要，避免将无效引用拼入目标服务配置。
            if (PipelineImageArtifact.from(image.nodeName(), image.image(), image.digest()) == null) {
                throw error(prefix + "归档镜像引用或摘要无效");
            }
            // 仓库地址可含端口，最后一个冒号之后才是标签。
            int separator = image.image().lastIndexOf(':');
            PlatformAppService target = stored.get(key);
            // 以原始草稿中的仓库为准，构建产物不能改变目标仓库或恢复待删除的服务。
            if (target == null || Boolean.TRUE.equals(target.getPendingDelete())
                    || !image.image().substring(0, separator)
                            .equals(AppSnapshot.parseMap(target.getDesiredJson()).get("imageRepo"))) {
                throw error(prefix + "目标服务的镜像仓库与构建产物不一致");
            }
            // 摘要随标签一起下发，同一服务已指定手工标签时保留原有冲突提示。
            if (tags.putIfAbsent(key, image.image().substring(separator + 1) + "@" + image.digest()) != null) {
                throw error("同一服务只能选择构建产物或手工镜像标签");
            }
            LinkedHashMap<String, Object> buildSource = new LinkedHashMap<>(source);
            buildSource.put("nodeName", artifact.nodeName());
            if (run.getSourceJson() != null) {
                // 记录本节点关联的提交摘要，发布说明按提交去重。
                buildSource.put("commits", notes.include(run, artifact.nodeName()));
            }
            sources.put(key, buildSource);
        }
        return sources;
    }

    /**
     * 镜像覆盖只改变本次计算使用的服务行，保留原始行供自动部署复核。
     *
     * @param rows 按台账顺序排列的有效配置，含本次镜像和构建来源
     * @param overridden 相对已保存配置确有变化、待创建发布时按原版本号写回的行
     */
    private record EffectiveServices(List<PlatformAppService> rows, List<PlatformAppService> overridden) {
    }

    /**
     * 服务差异和应用设置分别计算，应用设置只在生成预览明细时作为独立变更列出。
     *
     * @param services 依照原顺序列出的全部服务变更，含未勾选项和待删除项
     * @param byKey 按服务键查找变更，供勾选校验和下一版快照合并使用
     * @param rowsByKey 镜像覆盖后的服务配置，供预览读取目标镜像
     * @param settings 当前保存的应用设置，只有勾选应用设置时才写入快照
     * @param appFields 与线上应用设置不同的字段
     */
    private record ReleaseChanges(List<AppPending.Change> services, Map<String, AppPending.Change> byKey,
                                  Map<String, PlatformAppService> rowsByKey, Map<String, Object> settings,
                                  List<String> appFields) {
    }

    /**
     * 预览、手动发布与流水线自动部署共用同一计算顺序。这里只生成计划，写入由创建发布的事务完成。
     *
     * @param app 已核对租户归属的目标应用
     * @param selectedKeys 服务键及应用设置键，可为空，按首次勾选顺序去重
     * @param images 按服务键提供的手工镜像标签，可为空
     * @param artifacts 本次明确选择的构建产物，未选择时为空列表
     * @param automatic 是否需要按自动部署的约束复核线上服务和原始草稿
     * @return 下一版快照、变更明细、应补选的服务、检查结果及待写回的配置
     */
    private Plan plan(PlatformApplication app, List<String> selectedKeys, Map<String, String> images,
                      List<BuildArtifact> artifacts, boolean automatic) {
        // 编辑草稿可同时解除复制绑定要求。先读要求，避免旧草稿使用并发编辑后的豁免。
        AppCopyBindings.Pending copyPending = copyBindings.pendingForRelease(app.getId());
        // 线上快照是服务差异、灰度限制和保留清单的共同基线。
        AppSnapshot live = liveSnapshot(app);
        // 原始草稿保留版本号，自动部署复核和正式写回都以这次读取为准。
        List<PlatformAppService> stored = services.selectByApp(app.getId());
        // 按服务键索引原始草稿，供校验构建产物归属和应用镜像覆盖。
        Map<String, PlatformAppService> storedByKey = indexServices(stored);
        // 忽略空项和重复勾选，保留用户选择顺序，供补选提示和提交说明使用。
        List<String> selected = selectedKeys == null ? List.of()
                : selectedKeys.stream().filter(key -> key != null && !key.isBlank()).distinct().toList();

        Map<String, String> tags = new HashMap<>(images == null ? Map.of() : images);
        ReleaseNotes notes = new ReleaseNotes();
        // 核对产物归属，将归档的标签和摘要加入本次覆盖，并保留各服务的构建来源。
        Map<String, Map<String, Object>> sources =
                applyArtifacts(app, artifacts, selected, storedByKey, tags, automatic, notes);
        // 先覆盖镜像再比较差异，草稿与线上相同时也能单独发布新标签。
        EffectiveServices effective = applyImageOverrides(stored, selected, tags, sources, automatic);
        List<String> errors = new ArrayList<>();
        // 无法应用的标签仍需逐项提示，不能因前一步跳过了对应服务而漏报。
        validateImageTargets(tags.keySet(), selected, storedByKey, errors);

        // 本次使用当前依赖台账，未改草稿的服务也可能受连接信息变化影响。
        List<PlatformAppDependency> currentDeps = dependencyRows.selectByApp(app.getId());
        // 只比较线上已有的外部依赖，供自动部署检查和服务差异计算共用。
        Set<String> changedDeps = AppPending.changedDependencies(live.dependencies(), currentDeps);
        if (automatic) {
            for (String key : selected) {
                // 用覆盖前的草稿检查已有改动，避免将本次构建的镜像误判为未发布的修改。
                checkCleanTarget(live, storedByKey.get(key), key, changedDeps);
            }
        }
        // 使用覆盖后的配置计算全部服务变更，单独比较应用设置。
        ReleaseChanges changes = calculateChanges(app, live, effective.rows(), changedDeps);
        // 按勾选顺序追加灰度冲突和无改动提示，预览仍需返回其余变更明细。
        validateSelection(selected, live, changes, errors);

        // 未勾选的草稿也要提供预览目标镜像，待删除项没有目标配置。
        Map<String, Map<String, Object>> desiredByKey = pendingDesired(changes);
        // 只把勾选的变更合入线上服务，未勾选的草稿留待后续发布。
        Map<String, Map<String, Object>> next = buildNextServices(live, selected, changes.byKey(), desiredByKey);
        // 先列出引用的新服务，再补受依赖变化影响的服务，等待用户明确勾选。
        Set<String> required = findRequiredServices(selected, changes, desiredByKey, changedDeps);
        if (!selected.isEmpty() && next.isEmpty()) {
            errors.add("发布后应用至少要保留一个服务");
        }
        // 复用线上清单只影响渲染范围，引用方需要重新渲染时仍使用它的线上配置。
        Set<String> retained = findRetainedServices(app, live, selected, next);
        // 勾选 @app 才带上新的应用设置，快照始终保留完整的服务集合。
        AppSnapshot snapshot = new AppSnapshot(next, currentDeps,
                selected.contains(AppSettings.KEY) ? changes.settings() : live.app(), retained);
        // 对照最先读取的绑定要求，检查本次发布涉及的资源、依赖和入口。
        errors.addAll(copyBindings.releaseProblems(copyPending, app, snapshot, selected));

        // 明确指定产物的提交已收集，只为实际更换且锁定摘要的其他镜像查找归档。
        Map<String, String> pinned = changedPinnedImages(selected, sources.keySet(), next, live);
        if (!pinned.isEmpty() && errors.isEmpty()) {
            // 仅需补选服务时仍展示提交说明，已有表单或绑定错误时不查询归档。
            collectReleaseNotes(app, pinned, notes);
        }
        List<AppPending.Change> details = changes.services();
        if (!changes.appFields().isEmpty()) {
            // 应用设置始终排在展示列表首位，不参与服务引用或删除判断。
            details = new ArrayList<>(details);
            details.add(0, new AppPending.Change(AppSettings.KEY, "CHANGED", changes.appFields()));
        }
        return new Plan(snapshot, details, selected, new ArrayList<>(required), errors, effective.overridden(),
                desiredByKey, live, notes.messages());
    }

    /** 同一服务键沿用最后读取到的记录，发布和预览仍按原列表顺序计算差异。 */
    private static Map<String, PlatformAppService> indexServices(List<PlatformAppService> rows) {
        Map<String, PlatformAppService> byKey = new HashMap<>();
        rows.forEach(row -> byKey.put(row.getServiceKey(), row));
        return byKey;
    }

    /** 保留原服务行供自动部署复核。仅为勾选且未删除的服务生成覆盖后的行和待写回记录。 */
    private static EffectiveServices applyImageOverrides(List<PlatformAppService> stored, List<String> selected,
            Map<String, String> tags, Map<String, Map<String, Object>> sources, boolean automatic) {
        List<PlatformAppService> rows = new ArrayList<>();
        List<PlatformAppService> overridden = new ArrayList<>();
        for (PlatformAppService row : stored) {
            String key = row.getServiceKey();
            String tag = tags.get(key);
            if (tag == null || tag.isBlank() || !selected.contains(key)
                    || Boolean.TRUE.equals(row.getPendingDelete())) {
                rows.add(row);
                continue;
            }
            // 从已保存的配置复制，不能把本次覆盖写入原始草稿对象。
            Map<String, Object> current = AppSnapshot.parseMap(row.getDesiredJson());
            Map<String, Object> desired = new LinkedHashMap<>(current);
            desired.put("imageTag", tag.trim());
            // 用原有复制占位符和节点端口校验新配置，自动部署也要经过相同的校验。
            Map<String, Object> normalized = AppServiceDesired.normalize(desired,
                    AppCopyBindings.retainedResourceSlots(current), AppServiceDesired.nodePort(current));
            if (!automatic) {
                // 只有手动发布采用规范化结果，自动部署不能给旧配置补写表单默认值。
                desired = normalized;
            }
            Map<String, Object> source = sources.get(key);
            if (source != null) {
                // 仅显式选择的构建产物带有本次构建节点和提交来源。
                desired.put("buildSource", source);
            }
            PlatformAppService effective = new PlatformAppService();
            effective.setId(row.getId());
            effective.setAppId(row.getAppId());
            effective.setServiceKey(key);
            effective.setPendingDelete(row.getPendingDelete());
            effective.setVersion(row.getVersion());
            effective.setDesiredJson(JSON.writeValueAsString(desired));
            rows.add(effective);

            // 与草稿比较决定是否回写，与线上快照的比较留给发布差异计算。
            if (!AppPending.changedFields(current, desired).isEmpty()) {
                PlatformAppService patch = new PlatformAppService();
                patch.setId(row.getId());
                patch.setServiceKey(key);
                // 正式发布在事务内用原版本号做乐观锁更新，预览不会写入。
                patch.setVersion(row.getVersion());
                patch.setDesiredJson(effective.getDesiredJson());
                patch.setUpdatedAt(new Date());
                overridden.add(patch);
            }
        }
        return new EffectiveServices(rows, overridden);
    }

    /** 按提交的镜像键逐项校验，空标签也不能指向未勾选、缺失或待删除的服务。 */
    private static void validateImageTargets(Set<String> targets, List<String> selected,
            Map<String, PlatformAppService> storedByKey, List<String> errors) {
        for (String key : targets) {
            PlatformAppService row = storedByKey.get(key);
            if (!selected.contains(key) || row == null || Boolean.TRUE.equals(row.getPendingDelete())) {
                errors.add("镜像 tag 只能用于本次勾选的、非删除的服务：" + key);
            }
        }
    }

    /** 差异覆盖全部待发布项，服务和应用设置分别计算。 */
    private static ReleaseChanges calculateChanges(PlatformApplication app, AppSnapshot live,
            List<PlatformAppService> rows, Set<String> changedDeps) {
        // 连接信息变化也算引用方的改动，线上仍有但台账已缺失的服务按待删除处理。
        List<AppPending.Change> changes = AppPending.compute(live.services(), rows, changedDeps);
        Map<String, AppPending.Change> byKey = new LinkedHashMap<>();
        changes.forEach(change -> byKey.put(change.key(), change));
        // 目标镜像从覆盖后的配置读取，不能回到原始草稿。
        Map<String, PlatformAppService> rowsByKey = indexServices(rows);
        // 链路追踪、网格等应用级变更独立于服务，用户可以只勾选应用设置。
        Map<String, Object> settings = AppSnapshot.parseMap(app.getSettingsJson());
        // 单独计算应用设置的字段差异，供校验是否选中了有效的应用级变更。
        List<String> appFields = AppPending.changedFields(live.app(), settings);
        return new ReleaseChanges(changes, byKey, rowsByKey, settings, appFields);
    }

    /** 每个勾选项保留首个适用的错误。服务灰度限制优先于该服务没有改动的提示。 */
    private static void validateSelection(List<String> selected, AppSnapshot live, ReleaseChanges changes,
                                          List<String> errors) {
        // 灰度以线上快照为准，草稿可能已经被编辑。
        List<String> inCanary = AppCanary.activeKeys(live);
        for (String key : selected) {
            boolean appSettings = AppSettings.KEY.equals(key);
            if (inCanary.contains(key)) {
                errors.add("服务 " + key + " 灰度中，先全量或回退");
            } else if (appSettings && changes.appFields().isEmpty()) {
                errors.add("应用设置没有待发布的改动");
            } else if (appSettings && !inCanary.isEmpty() && !Objects.equals(
                    AppSettings.l7Waypoint(live.app()), AppSettings.l7Waypoint(changes.settings()))) {
                // 灰度期间禁止切入或切出 L7、切换 waypoint，单独调整链路追踪仍可发布。
                errors.add("有服务在灰度（" + String.join("、", inCanary) + "），先全量或回退再改网格");
            } else if (!appSettings && !changes.byKey().containsKey(key)) {
                errors.add("服务 " + key + " 没有待发布的改动");
            }
        }
    }

    /** 预览展示全部非删除变更的目标镜像，包括本次未勾选的服务。 */
    private static Map<String, Map<String, Object>> pendingDesired(ReleaseChanges changes) {
        Map<String, Map<String, Object>> desiredByKey = new HashMap<>();
        for (AppPending.Change change : changes.services()) {
            if (!"DELETED".equals(change.type())) {
                PlatformAppService row = changes.rowsByKey().get(change.key());
                desiredByKey.put(change.key(), AppSnapshot.parseMap(row.getDesiredJson()));
            }
        }
        return desiredByKey;
    }

    /** 按线上服务键排序合并变更。应用设置和没有变更的勾选项不参与服务合并。 */
    private static Map<String, Map<String, Object>> buildNextServices(AppSnapshot live, List<String> selected,
            Map<String, AppPending.Change> byKey, Map<String, Map<String, Object>> desiredByKey) {
        Map<String, Map<String, Object>> next = new TreeMap<>(live.services());
        for (String key : selected) {
            AppPending.Change change = byKey.get(key);
            if (change == null) {
                continue;
            }
            if ("DELETED".equals(change.type())) {
                next.remove(key);
            } else {
                next.put(key, desiredByKey.get(key));
            }
        }
        return next;
    }

    /** 按首次出现顺序提示补选。直接引用的新服务在前，受外部依赖变化影响的服务在后。 */
    private static Set<String> findRequiredServices(List<String> selected, ReleaseChanges changes,
            Map<String, Map<String, Object>> desiredByKey, Set<String> changedDeps) {
        // 已上线的被引用服务可沿用线上配置，只有未勾选的新增服务需要补选。
        Set<String> unreleased = changes.byKey().values().stream()
                .filter(change -> "ADDED".equals(change.type()) && !selected.contains(change.key()))
                .map(AppPending.Change::key).collect(Collectors.toCollection(LinkedHashSet::new));
        Set<String> required = new LinkedHashSet<>();
        for (String key : selected) {
            Map<String, Object> desired = desiredByKey.get(key);
            if (desired == null) {
                continue;
            }
            // 按勾选和引用的出现顺序去重，仅提示直接引用，不自动扩大本次发布范围。
            AppServiceDesired.references(desired).stream().filter(unreleased::contains).forEachOrdered(required::add);
        }
        if (selected.isEmpty() || changedDeps.isEmpty()) {
            return required;
        }
        // 发布按当前依赖台账渲染，连接信息变动时未勾选的引用方也会受到影响。
        Set<String> dependencyFields = changedDeps.stream()
                .map(AppPending::dependencyField).collect(Collectors.toSet());
        for (AppPending.Change change : changes.services()) {
            if ("CHANGED".equals(change.type()) && !selected.contains(change.key())
                    && change.fields().stream().anyMatch(dependencyFields::contains)) {
                required.add(change.key());
            }
        }
        return required;
    }

    /** 只有存在可复用的线上清单，且本次未勾选应用设置时，才保留未受影响的服务。 */
    private Set<String> findRetainedServices(PlatformApplication app, AppSnapshot live, List<String> selected,
            Map<String, Map<String, Object>> next) {
        if (selected.contains(AppSettings.KEY) || app.getLiveReleaseNo() == null || app.getLiveReleaseNo() <= 0) {
            return Set.of();
        }
        // 按原发布号核对线上清单，缺少清单时需要重新渲染所有服务。
        PlatformAppRelease online = releases.selectByNo(app.getId(), app.getLiveReleaseNo());
        if (online == null || online.getManifest() == null || online.getManifest().isBlank()) {
            return Set.of();
        }
        return live.retainedFor(selected, next);
    }

    /** 只对新增或更换的摘要镜像反查归档，跳过已有显式构建来源和本次删除的服务。 */
    private static Map<String, String> changedPinnedImages(List<String> selected, Set<String> explicitSources,
            Map<String, Map<String, Object>> next, AppSnapshot live) {
        Map<String, String> pinned = new LinkedHashMap<>();
        for (String key : selected) {
            if (explicitSources.contains(key) || !next.containsKey(key)) {
                continue;
            }
            // 使用完整镜像引用与线上版本对比，避免仅调整副本时重复收录历史提交。
            String image = AppServiceDesired.image(next.get(key));
            Map<String, Object> before = live.services().get(key);
            if (image.contains("@sha256:") && (before == null || !image.equals(AppServiceDesired.image(before)))) {
                pinned.put(key, image);
            }
        }
        return pinned;
    }

    /** 批量反查本次镜像对应的流水线，按勾选顺序追加可追溯的提交说明。 */
    private void collectReleaseNotes(PlatformApplication app, Map<String, String> pinned, ReleaseNotes notes) {
        // 归档按租户、集群、命名空间和完整镜像引用匹配，未匹配的镜像不补写提交信息。
        Map<String, ReleaseArtifactLookup.Match> matches = artifactLookup.find(app, pinned);
        for (String key : pinned.keySet()) {
            ReleaseArtifactLookup.Match match = matches.get(key);
            if (match != null) {
                // 只收录对应镜像节点上游的提交，同一提交在本次发布中只显示一次。
                notes.include(match.run(), match.nodeName());
            }
        }
    }

    private AppReleasePreviewView.Change toChange(AppPending.Change c, Plan plan) {
        Map<String, Object> before = plan.live.services().get(c.key());
        String from = before == null ? null : AppServiceDesired.image(before);
        Map<String, Object> after = plan.desiredByKey.get(c.key());
        return new AppReleasePreviewView.Change(c.key(), c.type(), c.fields(), from,
                after == null ? null : AppServiceDesired.image(after));
    }

    // ------------------------------------------------------------------ 内部

    AppSnapshot liveSnapshot(PlatformApplication app) {
        int no = app.getLiveReleaseNo() == null ? 0 : app.getLiveReleaseNo();
        if (no <= 0) {
            return AppSnapshot.empty();
        }
        PlatformAppRelease release = releases.selectByNo(app.getId(), no);
        return release == null ? AppSnapshot.empty() : AppSnapshot.parse(release.getSnapshotJson());
    }

    private List<AppObjectRefDTO> liveObjects(PlatformApplication app) {
        int no = app.getLiveReleaseNo() == null ? 0 : app.getLiveReleaseNo();
        PlatformAppRelease release = no <= 0 ? null : releases.selectByNo(app.getId(), no);
        return release == null ? List.of() : parseObjects(release.getObjectsJson());
    }

    /** 从线上灰度配置组装权重、匹配条件和灰度节点状态，未开启灰度时不返回灰度行。 */
    private static AppOverviewView.Canary canaryRow(PlatformApplication app, String key,
                                                    Map<String, Object> liveDesired, Map<String, String> states) {
        AppCanary.Spec spec = AppCanary.of(liveDesired);
        if (spec == null) {
            return null;
        }
        // 按灰度节点键生成实际对象名，避免将稳定版的状态展示为灰度状态。
        String name = AppObjectNames.objectName(app.getSlug(), AppCanary.nodeKey(key));
        return new AppOverviewView.Canary(spec.weight(),
                spec.header() == null ? null : spec.header().name(),
                spec.header() == null ? null : spec.header().value(),
                AppServiceDesired.image(spec.desired()), spec.replicas(), states.getOrDefault(name, "UNKNOWN"),
                spec.external());
    }

    /**
     * 按对象名返回线上工作负载状态，并分别回填 Service 的实际 NodePort 和工作负载的 Pod 异常。
     * 执行面状态查询失败时保留已有结果，未取得状态的对象由概览负责显示。
     */
    private Map<String, String> liveStates(PlatformApplication app, Map<String, Integer> nodePorts,
                                           Map<String, List<String>> podIssues) {
        // 只读取线上发布记录中的对象清单，尚未发布的草稿不发起状态查询。
        List<AppObjectRefDTO> objects = liveObjects(app);
        Map<String, String> out = new HashMap<>();
        if (objects.isEmpty()) {
            return out;
        }
        try {
            AppStatusRequestDTO req = new AppStatusRequestDTO();
            req.setClusterId(app.getClusterId());
            // 从应用记录恢复租户和命名空间分配信息，供执行面校验资源归属。
            req.setContext(AppExecutionContext.from(app));
            req.setObjects(objects);
            // 一次查询整份清单，工作负载和同名 Service 的结果分别处理。
            AppStatusResultDTO result = client.status(req);
            if (result == null || result.getObjects() == null) {
                return out;
            }
            for (AppObjectStatusDTO status : result.getObjects()) {
                // 在同一次异常处理内逐项回填，中途失败时保留已处理的对象。
                collectLiveState(status, out, nodePorts, podIssues);
            }
        } catch (RuntimeException e) {
            // 保留已收集的结果，由概览对缺少状态的已部署对象显示 UNKNOWN。
            log.warn("应用 {} 概览读取对象状态失败", app.getId(), FailureDiagnostics.diagnostic(e));
        }
        return out;
    }

    /** 工作负载按对象名记录状态和 Pod 异常，同名 Service 只补充实际端口。 */
    private static void collectLiveState(AppObjectStatusDTO status, Map<String, String> states,
                                         Map<String, Integer> nodePorts, Map<String, List<String>> podIssues) {
        if ("Deployment".equals(status.getKind()) || "StatefulSet".equals(status.getKind())) {
            states.put(status.getName(), status.getState());
            if (status.getPodIssues() != null && !status.getPodIssues().isEmpty()) {
                podIssues.put(status.getName(), status.getPodIssues());
            }
        } else if ("Service".equals(status.getKind()) && status.getNodePort() != null) {
            nodePorts.put(status.getName(), status.getNodePort());
        }
    }

    private int nextReleaseNo(String appId) {
        Integer max = releases.selectMaxNo(appId);
        return (max == null ? 0 : max) + 1;
    }

    private AppReleaseView releaseView(PlatformApplication app, PlatformAppRelease r, boolean detail) {
        boolean live = app.getLiveReleaseNo() != null && app.getLiveReleaseNo().equals(r.getReleaseNo());
        List<String> promoted = r.getPromotionServices() == null ? List.of()
                : List.of(JSON.readValue(r.getPromotionServices(), String[].class));
        return new AppReleaseView(r.getReleaseNo(), r.getType(), r.getSourceReleaseNo(), r.getSourceAppId(), promoted, r.getNote(), r.getStatus(),
                r.getCreatedBy(), r.getCreatedAt(), live,
                detail ? AppSnapshot.parseMap(r.getSnapshotJson()) : null,
                detail ? parseObjects(r.getObjectsJson()) : null);
    }

    private AppExecutionView executionView(PlatformAppExecution e) {
        if (e == null) {
            return null;
        }
        PlatformAppRelease r = e.getReleaseNo() == null ? null : releases.selectByNo(e.getAppId(), e.getReleaseNo());
        return new AppExecutionView(e.getId(), e.getAppId(), e.getReleaseNo(), e.getStatus(),
                e.getStage(), e.getMessage(), e.getStartedBy(), e.getStartedAt(), e.getFinishedAt(),
                r == null ? null : r.getType());
    }

    static List<AppObjectRefDTO> parseObjects(String json) {
        return json == null || json.isBlank() ? List.of() : JSON.readValue(json, OBJECT_LIST);
    }

    private static Set<String> objectIds(List<AppObjectRefDTO> objects) {
        Set<String> out = new LinkedHashSet<>();
        if (objects != null) {
            objects.forEach(o -> out.add(o.getKind() + "/" + o.getName()));
        }
        return out;
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}

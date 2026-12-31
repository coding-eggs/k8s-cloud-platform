package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSettings;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.models.AppServiceRequest;
import com.coding.platformapi.models.AppServiceView;
import com.coding.platformapi.models.AppSettingsRequest;
import com.coding.platformapi.models.AppSettingsView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.coding.platformapi.registry.RegistryTargetResolver;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * 服务的期望配置（增删改）。只动 desired，不碰线上：发布时才按勾选生成快照。
 *
 * <p>key 规则：DNS 标签、至多 20 字符（对象名 {@code <slug>-<key>} 要装进 63）、创建后不可改、
 * 与依赖共用一个命名空间。不能以 -env / -secret / -headless / -files / -canary 结尾：台账按这些后缀把对象归并回服务，
 * 允许的话 {@code api-env} 会和 api 的 ConfigMap 混成同一个服务。
 */
@Slf4j
@Service
public class AppServiceConfigService {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Pattern KEY = Pattern.compile("^[a-z]([a-z0-9-]{0,18}[a-z0-9])?$");
    private static final List<String> RESERVED_SUFFIXES = List.of("-env", "-secret", "-headless", "-files",
            AppCanary.SUFFIX);

    private final PlatformApplicationMapper apps;
    private final PlatformAppServiceMapper services;
    private final PlatformAppDependencyMapper dependencies;
    private final PlatformAppReleaseMapper releases;

    private final PlatformAppExecutionMapper executions;
    private final HarborInstallLocator harbor;
    private final AppFeatureGate featureGate;
    private final IngressPortService ports;
    private final IngressListenerSync listeners;
    private final NodePortAllocator nodePorts;
    private final AppVolumeGuard volumeGuard;
    private final AppCopyBindings copyBindings;
    private final AppControlPlaneGuard controlPlane;

    public AppServiceConfigService(PlatformApplicationMapper apps, PlatformAppServiceMapper services,
                                   PlatformAppDependencyMapper dependencies, PlatformAppReleaseMapper releases,
                                   PlatformAppExecutionMapper executions,
                                   HarborInstallLocator harbor, AppFeatureGate featureGate,
                                   IngressPortService ports, IngressListenerSync listeners,
                                   NodePortAllocator nodePorts,
                                   AppVolumeGuard volumeGuard, AppCopyBindings copyBindings,
                                   AppControlPlaneGuard controlPlane) {
        this.controlPlane = controlPlane;
        this.copyBindings = copyBindings;
        this.nodePorts = nodePorts;
        this.ports = ports;
        this.listeners = listeners;
        this.apps = apps;
        this.services = services;
        this.dependencies = dependencies;
        this.releases = releases;
        this.executions = executions;
        this.harbor = harbor;
        this.featureGate = featureGate;
        this.volumeGuard = volumeGuard;
    }

    /**
     * 用户自己设了 imagePullSecrets、且镜像在平台 Harbor 上时，把平台托管的 {@code platform-registry-pull}
     * 并进去（用户的在前，去重）。保存时合并而不是渲染时注入：它成为存进快照、随勾选发布的一次真实改动，
     * 回滚逐字还原，也不会因为 Harbor 状态变化让未勾选的服务被重启。列表为空 / 非平台 Harbor 镜像原样不动
     * （空列表时 Pod 走 default SA，SA 上本来就挂着这个 Secret）。
     */
    Map<String, Object> withPlatformPullSecret(Map<String, Object> desired) {
        if (!(desired.get("imagePullSecrets") instanceof List<?> user) || user.isEmpty()) {
            return desired;
        }
        String host = RegistryTargetResolver.hostOf(String.valueOf(desired.get("imageRepo")));
        if (host.isEmpty() || !harbor.isPlatformHost(host)) {
            return desired;
        }
        LinkedHashSet<String> names = new LinkedHashSet<>();
        user.forEach(o -> names.add(String.valueOf(o)));
        names.add(RegistryPullSecretService.SECRET_NAME);
        List<String> merged = new ArrayList<>(names);
        Map<String, Object> out = new LinkedHashMap<>(desired);
        out.put("imagePullSecrets", merged);
        return out;
    }

    /**
     * 为应用新增服务配置。
     *
     * @param req 所属应用、待新增的服务键及服务配置
     * @param tenantId 租户标识
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppServiceView create(AppServiceRequest req, String tenantId) {
        // 先在当前租户的应用范围内定位要新增服务的目标。
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        String key = req.getServiceKey();
        // 服务键会参与生成集群对象名称，先校验其格式。
        assertValidKey(key);
        // 先整理服务配置，显式配置镜像拉取凭据时再按需补充平台凭据。
        Map<String, Object> desired = withPlatformPullSecret(AppServiceDesired.normalize(req.getDesired()));
        // 按调用者身份检查新服务是否允许调度到控制面节点。
        controlPlane.assertAllowed(Map.of(key, desired));
        // 新建没有旧配置，按合并应用设置后的生效配置检查首次启用的功能。
        checkFeatures(app, null, desired);
        // 在分配端口前确认当前身份可以使用所声明的卷。
        volumeGuard.assertAllowed(desired);
        // 依赖和服务共用引用名称，复制后尚待绑定的依赖也可能占用该名称。
        if (dependencies.selectByKey(app.getId(), key) != null || copyBindings.reservedDependency(app.getId(), key)) {
            throw error("名称 " + key + " 已被依赖占用");
        }
        // 按服务暴露配置核对或分配 NodePort，并将结果放入待保存的草稿。
        desired = nodePorts.assign(app, key, desired);
        // 网关入口单独锁定端口，返回值用来区分本次新分配和沿用的端口。
        boolean allocated = lockGatewayPort(app, key, desired);
        // 端口查询可能读取集群。拿命名空间锁后只做数据库操作，冲突时本事务内的端口写入一起回滚。
        services.lockNamespace(app.getClusterId(), app.getNamespace());
        // 在命名空间锁内核对实际工作负载名称，防止与其他应用的已占用名称冲突。
        AppWorkloadNames.requireAvailable(services, app.getClusterId(), app.getNamespace(), app.getId(), app.getSlug(), List.of(key));
        // 再检查同一应用内的同名服务，只有待删除且未参与发布的残留行能被替换。
        PlatformAppService existing = services.selectByKey(app.getId(), key);
        if (existing != null) {
            // 待删除且从未发布过的残行没有任何意义，让位给新服务
            if (Boolean.TRUE.equals(existing.getPendingDelete()) && !isPublished(app, key)) {
                services.deleteById(existing.getId());
            } else {
                throw error("服务 " + key + " 已存在");
            }
        }
        PlatformAppService row = new PlatformAppService();
        row.setAppId(app.getId());
        row.setServiceKey(key);
        row.setDesiredJson(JSON.writeValueAsString(desired));
        row.setPendingDelete(false);
        row.setCreatedAt(new Date());
        row.setUpdatedAt(new Date());
        try {
            services.insert(row);
        } catch (DuplicateKeyException e) {
            // 只放这次新分到的：并发建同名服务时输家拿到的是赢家的端口
            if (allocated) {
                ports.release(app.getId(), key);
            }
            throw error("服务 " + key + " 已存在");
        }
        return view(app.getId(), key, desired, false, 0);
    }

    /**
     * 修改已有服务的期望配置。
     *
     * @param req 所属应用、目标服务键及修改后的期望配置
     * @param tenantId 租户标识
     */
    @Transactional
    public AppServiceView update(AppServiceRequest req, String tenantId) {
        // 按生效租户核对应用归属，后续按该应用标识读取服务。
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        // 以应用和服务键定位现有草稿，取得原配置和并发更新版本。
        PlatformAppService row = require(app, req.getServiceKey());
        // 线上仍有灰度时禁止从普通编辑入口修改该服务。
        requireNotInCanary(app, row.getServiceKey());
        if (Boolean.TRUE.equals(row.getPendingDelete())) {
            throw error("服务 " + row.getServiceKey() + " 已标记删除，不能再改");
        }
        if (req.getVersion() == null || !req.getVersion().equals(row.getVersion())) {
            throw conflict();
        }
        // 以库中当前草稿为基线判断哪些资源引用和端口可以沿用。
        Map<String, Object> before = AppSnapshot.parseMap(row.getDesiredJson());
        // 只允许保留原草稿已有的待绑定引用，旧 NodePort 用于区分沿用和重新指定。
        Map<String, Object> desired = AppServiceDesired.normalize(req.getDesired(), AppCopyBindings.retainedResourceSlots(before), AppServiceDesired.nodePort(before));
        // 停用持久化后清除不再需要的存储类占位。
        AppCopyBindings.discardUnusedStorageSlot(desired);
        if (!AppCopyBindings.hasUnboundPullSecret(desired)) {
            // 拉取凭据仍待绑定时跳过平台凭据补充，避免提前改变待绑定列表。
            desired = withPlatformPullSecret(desired);
        }
        // 复核修改后的调度配置，防止普通编辑绕过控制面限制。
        controlPlane.assertAllowed(Map.of(row.getServiceKey(), desired));
        // 对比新旧生效配置，只对本次新开的能力检查前置条件。
        checkFeatures(app, before, desired);
        // 以更新后的卷声明复核挂载权限。
        volumeGuard.assertAllowed(desired);
        // 复制草稿的入口尚未确认时暂缓分配，显式确认后走正常端口流程。
        boolean deferPort = !Boolean.TRUE.equals(req.getConfirmEntryPort())
                && copyBindings.pendingEntry(app.getId(), row.getServiceKey(), before);
        if (deferPort) {
            desired.remove("nodePort");
        } else {
            // 入口无需延后时，校验并补齐本次保存需要的 NodePort。
            desired = nodePorts.assign(app, row.getServiceKey(), desired);
        }
        // 延后确认的入口也跳过网关端口锁定，记录新分配结果供冲突时释放。
        boolean allocated = !deferPort && lockGatewayPort(app, row.getServiceKey(), desired);
        // 切离网关后，线上和活动发布都未使用的服务可立即释放端口，其他端口留到发布后再清理。
        if (AppServiceDesired.gatewayProtocol(before) != null && AppServiceDesired.gatewayProtocol(desired) == null
                && !isPublished(app, row.getServiceKey())) {
            ports.release(app.getId(), row.getServiceKey());
        }
        row.setDesiredJson(JSON.writeValueAsString(desired));
        row.setUpdatedAt(new Date());
        // 版本不匹配时只释放本次新分配的端口，不影响原服务仍在使用的端口。
        if (services.updateWithVersion(row) == 0) {
            if (allocated) {
                ports.release(app.getId(), row.getServiceKey());
            }
            throw conflict();
        }
        // 草稿写入成功后更新复制待办，仍需确认的暴露入口继续保留。
        copyBindings.savedService(app.getId(), row.getServiceKey(), !deferPort || desired.get("expose") == null);
        return view(app.getId(), row.getServiceKey(), desired, false, row.getVersion() + 1);
    }

    /**
     * HPA 区间（只在 HPA 字段变化时）+ 组件门禁（只拦从关到开）。门禁看生效配置（合并当前应用设置）：
     * 应用开着追踪时给服务选上语言 = 这个服务开始被追踪，同样要求组件可用。
     */
    private void checkFeatures(PlatformApplication app, Map<String, Object> before, Map<String, Object> after) {
        // 仅在 HPA 相关字段变化时检查新的伸缩范围。
        AppServiceDesired.validateHpaChange(before, after);
        // 取同一份应用设置，保证新旧服务配置的比较基线一致。
        Map<String, Object> settings = AppSnapshot.parseMap(app.getSettingsJson());
        // 先分别合并应用设置，再判断哪些功能在本次修改后才开始生效。
        featureGate.assertCanEnable(app.getClusterId(),
                AppSettings.effective(before, settings), AppSettings.effective(after, settings));
    }

    /**
     * 改应用设置（链路追踪 / 服务网格）：只写期望值，下次发布勾选「应用设置」后对全部服务生效。
     * 门禁只拦从关到开；waypoint 名变了查它存在且能处理服务流量。
     */
    public AppSettingsView updateSettings(AppSettingsRequest req, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        int current = app.getSettingsVersion() == null ? 0 : app.getSettingsVersion();
        if (req.getVersion() == null || req.getVersion() != current) {
            throw error("配置冲突：应用设置已被他人修改，请刷新后重试");
        }
        Map<String, Object> before = AppSnapshot.parseMap(app.getSettingsJson());
        Map<String, Object> after = AppSettings.normalize(req.getSettings());
        if (!Objects.equals(AppSettings.l7Waypoint(before), AppSettings.l7Waypoint(after))) {
            // 内部灰度设计 §5.2：切入 / 切出 L7 或换 waypoint 会让灰度的内部分流静默变化
            List<String> canaries = activeCanaryKeys(app);
            if (!canaries.isEmpty()) {
                throw error("有服务在灰度（" + String.join("、", canaries) + "），先全量或回退再改网格");
            }
        }
        featureGate.assertSettings(app, before, after);
        String json = after.isEmpty() ? null : JSON.writeValueAsString(after);
        if (apps.updateSettings(app.getId(), json, current, new Date()) == 0) {
            throw error("配置冲突：应用设置已被他人修改，请刷新后重试");
        }
        return new AppSettingsView(after, null, current + 1);
    }

    /** 线上或进行中的发布仍包含该服务时只标记待删除。两者都不包含时直接删除记录并尝试释放端口。 */
    @Transactional
    public void remove(AppServiceRequest req, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        PlatformAppService row = require(app, req.getServiceKey());
        String key = row.getServiceKey();
        requireNotInCanary(app, key);
        if (req.getVersion() == null || !req.getVersion().equals(row.getVersion())) {
            throw conflict();
        }
        // 删除前只检查仍要保留的服务，已标记待删除的服务不再阻止删除其引用目标。
        for (PlatformAppService other : services.selectByApp(app.getId())) {
            if (other.getServiceKey().equals(key) || Boolean.TRUE.equals(other.getPendingDelete())) {
                continue;
            }
            // 同时检查环境变量和配置文件中的引用，仍有引用时阻止删除。
            if (AppServiceDesired.references(AppSnapshot.parseMap(other.getDesiredJson())).contains(key)) {
                throw error("服务 " + key + " 仍被服务 " + other.getServiceKey() + " 引用，请先去掉引用");
            }
        }
        if (!isPublished(app, key)) {
            // 线上和活动发布均不包含此服务时，可直接删除草稿。
            services.deleteById(row.getId());
            // 同一事务内清理该服务的复制待办，入口也视为已处理。
            copyBindings.savedService(app.getId(), key, true);
            // 同步移除可能残留的监听并释放未上线的网关端口。
            releaseUnpublishedPort(app, key);
            return;
        }
        PlatformAppService patch = new PlatformAppService();
        patch.setId(row.getId());
        patch.setVersion(row.getVersion());
        patch.setPendingDelete(true);
        patch.setUpdatedAt(new Date());
        if (services.updateWithVersion(patch) == 0) {
            throw conflict();
        }
    }

    /**
     * 网关端口由应用端口池按服务锁定，重复保存沿用已有端口，端口不写入服务快照。
     *
     * @return 本次新分配端口时返回 true，保存失败时只释放本次新增的分配
     */
    private boolean lockGatewayPort(PlatformApplication app, String key, Map<String, Object> desired) {
        String protocol = AppServiceDesired.gatewayProtocol(desired);
        if (protocol == null) {
            return false;
        }
        IngressPortService.PortRange pool = ports.currentPool(app.getClusterId());
        if (pool == null) {
            throw error("集群未启用应用端口池（Istio 组件编辑里配置）");
        }
        return ports.lock(app.getClusterId(), app.getNamespace(), app.getId(), key, protocol, pool);
    }

    /** 没上过线的服务被删：端口释放；万一之前某次失败的发布已经同步过 listener，顺手摘掉（失败只记日志） */
    private void releaseUnpublishedPort(PlatformApplication app, String key) {
        if (ports.portOf(app.getId(), key) == null) {
            return;
        }
        try {
            // 仅排除目标应用的当前服务，监听同步时通过回调释放对应端口。
            listeners.syncReleasing(app.getClusterId(), app.getNamespace(),
                    p -> app.getId().equals(p.getAppId()) && key.equals(p.getServiceKey()),
                    () -> ports.release(app.getId(), key));
        } catch (RuntimeException e) {
            // 服务行已删，端口不能挂在不存在的服务名下：照样释放（没上过线，残留 listener 也没有路由挂着）
            ports.release(app.getId(), key);
            log.warn("删除服务 {}/{} 后同步 ListenerSet 失败（下次发布会补齐）", app.getId(), key, FailureDiagnostics.diagnostic(e));
        }
    }

    private PlatformAppService require(PlatformApplication app, String key) {
        PlatformAppService row = key == null ? null : services.selectByKey(app.getId(), key);
        if (row == null) {
            throw error("服务不存在：" + key);
        }
        return row;
    }

    /**
     * 已发布 = 在线上快照里，或在进行中（PENDING/RUNNING/INTERRUPTED）那次发布的快照里。
     * 后者必须算：首次发布还没跑完时直接删行，成功后线上就有一个台账里没有的孤儿服务。
     */
    private boolean isPublished(PlatformApplication app, String key) {
        if (inRelease(app.getId(), app.getLiveReleaseNo(), key)) {
            return true;
        }
        PlatformAppExecution active = executions.selectActiveByApp(app.getId());
        return active != null && inRelease(app.getId(), active.getReleaseNo(), key);
    }

    /** 灰度中（线上或进行中的那次发布带 canary 块）的服务锁住：只能全量或回退，否则 stable 会在灰度期间被改走 */
    private void requireNotInCanary(PlatformApplication app, String key) {
        for (AppSnapshot s : liveAndActiveSnapshots(app)) {
            if (AppCanary.of(s.services().get(key)) != null) {
                throw error("服务 " + key + " 灰度中，先全量或回退");
            }
        }
    }

    /** 线上或进行中的那次发布里正在灰度的服务（去重、按字母序） */
    private List<String> activeCanaryKeys(PlatformApplication app) {
        TreeSet<String> out = new TreeSet<>();
        liveAndActiveSnapshots(app).forEach(s -> out.addAll(AppCanary.activeKeys(s)));
        return new ArrayList<>(out);
    }

    private List<AppSnapshot> liveAndActiveSnapshots(PlatformApplication app) {
        PlatformAppExecution active = executions.selectActiveByApp(app.getId());
        List<AppSnapshot> out = new ArrayList<>();
        for (Integer no : Arrays.asList(app.getLiveReleaseNo(), active == null ? null : active.getReleaseNo())) {
            if (no == null || no <= 0) {
                continue;
            }
            PlatformAppRelease release = releases.selectByNo(app.getId(), no);
            if (release != null) {
                out.add(AppSnapshot.parse(release.getSnapshotJson()));
            }
        }
        return out;
    }

    private boolean inRelease(String appId, Integer releaseNo, String key) {
        if (releaseNo == null || releaseNo <= 0) {
            return false;
        }
        PlatformAppRelease release = releases.selectByNo(appId, releaseNo);
        return release != null && AppSnapshot.parse(release.getSnapshotJson()).services().containsKey(key);
    }

    private static void assertValidKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw error("服务名需为小写字母开头的 DNS 标签（小写字母、数字、连字符，至多 20 位）");
        }
        for (String suffix : RESERVED_SUFFIXES) {
            if (key.endsWith(suffix)) {
                throw error("服务名不能以 " + suffix + " 结尾");
            }
        }
    }

    private AppServiceView view(String appId, String key, Map<String, Object> desired, boolean pendingDelete,
                                int version) {
        Integer port = AppServiceDesired.gatewayProtocol(desired) == null ? null : ports.portOf(appId, key);
        return new AppServiceView(key, AppServiceDesired.kindOf(desired), desired, pendingDelete, version, port);
    }

    private static CloudPlatformException conflict() {
        return error("配置冲突：服务已被他人修改，请刷新后重试");
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}

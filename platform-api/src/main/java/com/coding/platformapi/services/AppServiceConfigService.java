package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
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
     * @param tenantId 租户标识
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AppServiceView create(AppServiceRequest req, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        String key = req.getServiceKey();
        assertValidKey(key);
        Map<String, Object> desired = withPlatformPullSecret(AppServiceDesired.normalize(req.getDesired()));
        controlPlane.assertAllowed(Map.of(key, desired));
        checkFeatures(app, null, desired);
        volumeGuard.assertAllowed(desired);
        if (dependencies.selectByKey(app.getId(), key) != null || copyBindings.reservedDependency(app.getId(), key)) {
            throw error("名称 " + key + " 已被依赖占用");
        }
        desired = nodePorts.assign(app, key, desired);
        boolean allocated = lockGatewayPort(app, key, desired);
        // 端口查询可能读取集群。拿命名空间锁后只做数据库操作，冲突时本事务内的端口写入一起回滚。
        services.lockNamespace(app.getClusterId(), app.getNamespace());
        AppWorkloadNames.requireAvailable(services, app.getClusterId(), app.getNamespace(), app.getId(), app.getSlug(), List.of(key));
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
     * @param tenantId 租户标识
     */
    @Transactional
    public AppServiceView update(AppServiceRequest req, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        PlatformAppService row = require(app, req.getServiceKey());
        requireNotInCanary(app, row.getServiceKey());
        if (Boolean.TRUE.equals(row.getPendingDelete())) {
            throw error("服务 " + row.getServiceKey() + " 已标记删除，不能再改");
        }
        if (req.getVersion() == null || !req.getVersion().equals(row.getVersion())) {
            throw conflict();
        }
        Map<String, Object> before = AppSnapshot.parseMap(row.getDesiredJson());
        Map<String, Object> desired = AppServiceDesired.normalize(req.getDesired(), AppCopyBindings.retainedResourceSlots(before), AppServiceDesired.nodePort(before));
        AppCopyBindings.discardUnusedStorageSlot(desired);
        if (!AppCopyBindings.hasUnboundPullSecret(desired)) {
            desired = withPlatformPullSecret(desired);
        }
        controlPlane.assertAllowed(Map.of(row.getServiceKey(), desired));
        checkFeatures(app, before, desired);
        volumeGuard.assertAllowed(desired);
        boolean deferPort = !Boolean.TRUE.equals(req.getConfirmEntryPort())
                && copyBindings.pendingEntry(app.getId(), row.getServiceKey(), before);
        if (deferPort) {
            desired.remove("nodePort");
        } else {
            desired = nodePorts.assign(app, row.getServiceKey(), desired);
        }
        boolean allocated = !deferPort && lockGatewayPort(app, row.getServiceKey(), desired);
        // 改离网关方式：没上过线的端口立即释放；线上还在用的等发布（PRECHECK）时再放，否则线上入口先断
        if (AppServiceDesired.gatewayProtocol(before) != null && AppServiceDesired.gatewayProtocol(desired) == null
                && !isPublished(app, row.getServiceKey())) {
            ports.release(app.getId(), row.getServiceKey());
        }
        row.setDesiredJson(JSON.writeValueAsString(desired));
        row.setUpdatedAt(new Date());
        if (services.updateWithVersion(row) == 0) {
            if (allocated) {
                ports.release(app.getId(), row.getServiceKey());
            }
            throw conflict();
        }
        copyBindings.savedService(app.getId(), row.getServiceKey(), !deferPort || desired.get("expose") == null);
        return view(app.getId(), row.getServiceKey(), desired, false, row.getVersion() + 1);
    }

    /**
     * HPA 区间（只在 HPA 字段变化时）+ 组件门禁（只拦从关到开）。门禁看生效配置（合并当前应用设置）：
     * 应用开着追踪时给服务选上语言 = 这个服务开始被追踪，同样要求组件可用。
     */
    private void checkFeatures(PlatformApplication app, Map<String, Object> before, Map<String, Object> after) {
        AppServiceDesired.validateHpaChange(before, after);
        Map<String, Object> settings = AppSnapshot.parseMap(app.getSettingsJson());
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
            if (AppServiceDesired.references(AppSnapshot.parseMap(other.getDesiredJson())).contains(key)) {
                throw error("服务 " + key + " 仍被服务 " + other.getServiceKey() + " 引用，请先去掉引用");
            }
        }
        if (!isPublished(app, key)) {
            services.deleteById(row.getId());
            copyBindings.savedService(app.getId(), key, true);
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
     * 网关方式：从应用端口池分配并锁定端口（一个服务一个端口，重复保存返回原端口；只换协议不换端口）。
     * 端口不写进 desired（spec §6.1）：它锁在服务上，不随快照 / 回滚变化。
     */
    /** @return true = 这次新分配了端口（保存失败时要放掉） */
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
            listeners.syncReleasing(app.getClusterId(), app.getNamespace(),
                    p -> app.getId().equals(p.getAppId()) && key.equals(p.getServiceKey()),
                    () -> ports.release(app.getId(), key));
        } catch (RuntimeException e) {
            // 服务行已删，端口不能挂在不存在的服务名下：照样释放（没上过线，残留 listener 也没有路由挂着）
            ports.release(app.getId(), key);
            log.warn("删除服务 {}/{} 后同步 ListenerSet 失败（下次发布会补齐）：{}", app.getId(), key, e.getMessage());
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

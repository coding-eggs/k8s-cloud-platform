package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppEventDTO;
import com.coding.common.models.app.AppEventsRequestDTO;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppPruneRequestDTO;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformApplicationResourceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformApplicationResource;
import com.coding.platformapi.app.AppObjectNames;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.models.ApplicationCreateRequest;
import com.coding.platformapi.models.ApplicationDeleteRequest;
import com.coding.platformapi.models.ApplicationOptionsView;
import com.coding.platformapi.models.ApplicationView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 应用台账：建、查、删与新建表单的可选项。服务、依赖、发布分别在
 * {@link AppServiceConfigService}、{@link AppDependencyService}、{@link AppReleaseService}。集群写入一律经 k8s-server。
 */
@Slf4j
@Service
public class ApplicationService {

    private final PlatformApplicationMapper apps;
    private final PlatformApplicationResourceMapper resources;
    private final PlatformAppServiceMapper appServices;
    private final PlatformTenantNamespaceMapper allocations;
    private final NamespaceAccessGuard namespaceGuard;
    private final K8sAppClient client;
    private final AppDependencyService appDependencies;
    private final PlatformAppExecutionMapper appExecutions;
    private final IngressPortService ingressPorts;
    private final IngressListenerSync ingressListeners;
    private final ClusterService clusters;

    public ApplicationService(PlatformApplicationMapper apps,
                              PlatformApplicationResourceMapper resources,
                              PlatformAppServiceMapper appServices,
                              PlatformTenantNamespaceMapper allocations,
                              NamespaceAccessGuard namespaceGuard,
                              K8sAppClient client,
                              AppDependencyService appDependencies,
                              PlatformAppExecutionMapper appExecutions,
                              IngressPortService ingressPorts,
                              IngressListenerSync ingressListeners,
                              ClusterService clusters) {
        this.clusters = clusters;
        this.ingressPorts = ingressPorts;
        this.ingressListeners = ingressListeners;
        this.apps = apps;
        this.resources = resources;
        this.appServices = appServices;
        this.allocations = allocations;
        this.namespaceGuard = namespaceGuard;
        this.client = client;
        this.appDependencies = appDependencies;
        this.appExecutions = appExecutions;
    }

    /**
     * 创建应用（只建台账，不部署）。
     *
     * @param req 待登记的应用信息及目标集群、命名空间
     * @param operator 创建应用的用户标识
     * @param tenantId 租户标识
     */
    public ApplicationView create(ApplicationCreateRequest req, String operator, String tenantId) {
        if (tenantId == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请先切换到某个租户（或显式指定 tenantId）再创建应用");
        }
        if (isBlank(req.getClusterId()) || isBlank(req.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择集群和命名空间");
        }
        if (isBlank(req.getName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请填写应用名");
        }
        // 分配表是安全边界：前端下拉只列本租户命名空间，接口层同样要挡
        namespaceGuard.assertAccessible(req.getClusterId(), req.getNamespace());
        return insertDraft(apps, req, operator, tenantId, null);
    }

    /** 创建应用的草稿记录。 */
    static ApplicationView insertDraft(PlatformApplicationMapper apps, ApplicationCreateRequest req,
                                       String operator, String tenantId, String settingsJson) {
        PlatformApplication row = new PlatformApplication();
        row.setId("app_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        row.setTenantId(tenantId);
        row.setClusterId(req.getClusterId());
        row.setNamespace(req.getNamespace());
        row.setName(req.getName().trim());
        row.setSlug(AppObjectNames.slug(row.getName()));
        row.setDisplayName(isBlank(req.getDisplayName()) ? row.getName() : req.getDisplayName());
        row.setDescription(req.getDescription());
        row.setStatus("DRAFT");
        row.setLiveReleaseNo(0);
        row.setSettingsJson(settingsJson);
        row.setCreatedBy(operator);
        row.setCreatedAt(new Date());
        row.setUpdatedAt(new Date());
        try {
            if (apps.insert(row) != 1) {
                throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, "命名空间分配已失效或尚未确认 UID");
            }
        } catch (DuplicateKeyException e) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该命名空间下已有同名应用或相同的工作负载名称前缀，请更换应用名：" + row.getName());
        }
        return view(row);
    }

    /**
     * 应用详情（台账字段与线上发布号）。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     */
    public ApplicationView get(String appId, String tenantId) {
        // 先按生效租户核对应用归属，再将台账记录转换为详情。
        return view(require(appId, tenantId));
    }

    /**
     * 应用自己的 Kubernetes 事件（现读，最多 limit 条）。
     *
     * <p>归属口径是 k8s-server 侧的机械过滤（平台标签 + 当前对象 UID）；这里只做一件业务事：
     * 为缺少服务标签的历史对象按对象名补齐服务 key。
     */
    public List<AppEventDTO> events(String appId, String tenantId, Integer limit, Boolean warningsOnly) {
        PlatformApplication app = require(appId, tenantId);
        AppEventsRequestDTO req = new AppEventsRequestDTO();
        req.setClusterId(app.getClusterId());
        req.setContext(AppExecutionContext.from(app));
        req.setNamespace(app.getNamespace());
        req.setAppId(app.getId());
        req.setLimit(limit);
        req.setWarningsOnly(warningsOnly);

        List<String> keys = appServices.selectByApp(app.getId()).stream()
                .map(PlatformAppService::getServiceKey)
                // 长 key 优先：api-v2 要排在 api 前面，否则 api 会先把 api-v2 的对象认走
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        List<AppEventDTO> events = new ArrayList<>(client.events(req));
        for (AppEventDTO e : events) {
            if (e.getServiceKey() == null || e.getServiceKey().isBlank()) {
                e.setServiceKey(serviceKeyOf(app.getSlug(), keys, e.getObjectName()));
            }
        }
        if (Boolean.TRUE.equals(warningsOnly)) {
            events.removeIf(e -> !"Warning".equalsIgnoreCase(e.getType()));
        }
        return events;
    }

    /**
     * 事件对象名 → 服务 key：等于某个服务对象名，或以「服务对象名-」开头（ReplicaSet / Pod）。
     *
     * <p>names 必须按长度降序传进来，避免一个 key 是另一个的前缀时先命中短的。
     */
    static String serviceKeyOf(String slug, List<String> keysByLengthDesc, String objectName) {
        if (objectName == null) {
            return null;
        }
        for (String key : keysByLengthDesc) {
            String name = AppObjectNames.objectName(slug, key);
            if (objectName.equals(name) || objectName.startsWith(name + "-")) {
                return key;
            }
        }
        return null;
    }

    /**
     * 应用列表（租户按归属收窄；管理员不传 tenantId 看全部）。
     *
     * @param clusterId 目标集群标识
     * @param tenantId 租户标识
     */
    public List<ApplicationView> list(String clusterId, String tenantId) {
        // 管理员（tenantId 为 null）= 看全部；mapper 里按需拼 tenant 条件。
        // clusterId 为空 = 本租户所有集群（应用页按租户展示，不跟顶栏集群走）
        Map<String, String> names = clusterNames(false);
        return apps.selectByTenant(tenantId, clusterId).stream().map(row -> {
            ApplicationView v = view(row);
            v.setClusterName(names.get(row.getClusterId()));
            return v;
        }).toList();
    }

    /** clusterId → 集群名（一次查全表；集群数量很小） */
    private Map<String, String> clusterNames(boolean enabledOnly) {
        Map<String, String> out = new HashMap<>();
        for (ClusterService.ClusterOption c : clusters.options()) {
            if (!enabledOnly || Integer.valueOf(1).equals(c.enabled())) {
                out.put(c.clusterId(), c.clusterName());
            }
        }
        return out;
    }

    /**
     * 删除应用：先删本应用台账里的集群对象（PVC 保留，数据不随应用消失），再软删台账。
     *
     * <p>为什么同步删而不是排一个操作：对象数量有限，删除是幂等的，
     * 而「台账没了但对象还在」会让这些资源永远失去归属。资源台账含历次发布（以及旧画布版本）写下的对象，
     * 所以旧画布建的应用也能在这里删干净。
     */
    public void delete(ApplicationDeleteRequest req, String operator, String tenantId) {
        PlatformApplication row = tenantId == null ? apps.selectById(req.getAppId())
                : AppGuard.require(apps, req.getAppId(), tenantId);
        if (row == null || row.getDeletedAt() != null) {
            return;
        }
        if (tenantId == null) {
            // 未指定租户的删除走直接查表路径，清理前仍须核对应用记录中的命名空间归属。
            AppGuard.checkOwnership(apps,row,null);
        }
        if (appExecutions.selectActiveByApp(req.getAppId()) != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "应用有进行中的发布，不能删除");
        }
        List<AppObjectRefDTO> stale = wholeOwnedObjects(req.getAppId());
        if (!stale.isEmpty()) {
            AppPruneRequestDTO prune = new AppPruneRequestDTO();
            prune.setClusterId(row.getClusterId());
            prune.setContext(AppExecutionContext.from(row));
            prune.setObjects(stale);
            // 删除应用时保留持久卷声明，清理请求只删除其余待清理对象。
            prune.setDeletePvc(false);
            client.prune(prune);
        }
        // 执行端必须能核实未删除的应用归属。清理失败时保留台账和依赖关系以便重试。
        appDependencies.clearMirrorSecrets(row);
        apps.softDelete(req.getAppId(), new Date());
        // 网关端口：对象已清掉，端口释放并同步命名空间 ListenerSet（失败只记日志：下次该命名空间发布会补齐）
        try {
            ingressListeners.syncReleasing(row.getClusterId(), row.getNamespace(),
                    p -> req.getAppId().equals(p.getAppId()), () -> ingressPorts.releaseApp(req.getAppId()));
        } catch (RuntimeException e) {
            // 应用已删，端口不能永远挂在它名下：照样释放（残留 listener 由该命名空间下次同步摘掉）
            ingressPorts.releaseApp(req.getAppId());
            log.warn("删除应用 {} 后同步 ListenerSet 失败", req.getAppId(), FailureDiagnostics.diagnostic(e));
        }
        // 依赖：CREATED 实例保留并转交中间件模块（删应用不静默删数据），引用行与依赖行清掉，
        // 否则实例会被一个已删除的应用永远占着、实例页也删不掉
        appDependencies.detachForAppDelete(req.getAppId());
    }

    /** 新建应用表单的可选项：命名空间与中间件商店同源（分配表），避免两处口径不一致。 */
    public ApplicationOptionsView options(String clusterId, String tenantId) {
        ApplicationOptionsView out = new ApplicationOptionsView();
        List<PlatformTenantNamespace> rows = isBlank(clusterId)
                ? (tenantId == null ? allocations.listAllActive() : allocations.listActiveByTenant(tenantId))
                : allocations.listActiveByCluster(clusterId);
        Map<String, String> names = clusterNames(true);
        long now = System.currentTimeMillis();
        List<PlatformTenantNamespace> mine = rows.stream()
                .filter(a -> tenantId == null || tenantId.equals(a.getTenantId()))
                .filter(a -> a.getNamespace() != null && names.get(a.getClusterId()) != null)
                .filter(a -> "ACTIVE".equals(a.getLifecycle()) && (a.getExpiresAt() == null || a.getExpiresAt() > now))
                .toList();
        out.setNamespaces(mine.stream().map(PlatformTenantNamespace::getNamespace)
                .distinct().sorted().toList());
        Map<String, ApplicationOptionsView.Target> unique = new LinkedHashMap<>();
        for (PlatformTenantNamespace a : mine) {
            ApplicationOptionsView.Target t = new ApplicationOptionsView.Target();
            t.setClusterId(a.getClusterId());
            t.setClusterName(names.get(a.getClusterId()));
            t.setNamespace(a.getNamespace());
            unique.putIfAbsent(a.getClusterId() + "/" + a.getNamespace(), t);
        }
        out.setTargets(unique.values().stream()
                .sorted(Comparator.comparing(ApplicationOptionsView.Target::getClusterName)
                        .thenComparing(ApplicationOptionsView.Target::getNamespace))
                .toList());
        return out;
    }

    private List<AppObjectRefDTO> wholeOwnedObjects(String appId) {
        Map<String, AppObjectRefDTO> unique = new LinkedHashMap<>();
        for (PlatformApplicationResource r : resources.selectByApp(appId)) {
            unique.putIfAbsent(r.getKind() + "/" + r.getName(), toRef(r));
        }
        return new ArrayList<>(unique.values());
    }

    private static AppObjectRefDTO toRef(PlatformApplicationResource r) {
        AppObjectRefDTO ref = new AppObjectRefDTO();
        ref.setApiVersion(r.getApiVersion());
        ref.setKind(r.getKind());
        ref.setNamespace(r.getNamespace());
        ref.setName(r.getName());
        return ref;
    }

    /** tenantId 非空 = 租户轨，必须等于台账归属；null = 管理员轨（权限码已在上层判过）。 */
    PlatformApplication require(String appId, String tenantId) {
        return AppGuard.require(apps, appId, tenantId);
    }

    static ApplicationView view(PlatformApplication row) {
        ApplicationView v = new ApplicationView();
        v.setId(row.getId());
        v.setTenantId(row.getTenantId());
        v.setClusterId(row.getClusterId());
        v.setNamespace(row.getNamespace());
        v.setName(row.getName());
        v.setSlug(row.getSlug());
        v.setDisplayName(row.getDisplayName());
        v.setDescription(row.getDescription());
        v.setStatus(row.getStatus());
        v.setLiveReleaseNo(row.getLiveReleaseNo());
        v.setCreatedAt(row.getCreatedAt());
        v.setUpdatedAt(row.getUpdatedAt());
        return v;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}

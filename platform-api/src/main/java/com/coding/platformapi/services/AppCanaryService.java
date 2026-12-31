package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppObjectNames;
import com.coding.platformapi.app.AppPending;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSettings;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.models.AppCanaryMetricsView;
import com.coding.platformapi.models.AppCanaryRequest;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 灰度操作见 docs/development/application-release.md §1.8。L7 网格时集群内调用也分流，external 控制网关流量。
 *
 * <p>每个操作都是一条普通发布：以线上快照为底，只改目标服务的 {@code canary} 块（或把它并回 stable），
 * 走与普通发布相同的执行路径。线上快照里某服务带 canary 块 = 正在灰度；live_release_no 只在执行成功时切换，
 * 所以失败的操作不会改变「是否在灰度」。
 */
@Service
public class AppCanaryService {

    public static final String TYPE_START = "CANARY_START";
    public static final String TYPE_UPDATE = "CANARY_UPDATE";
    public static final String TYPE_PROMOTE = "CANARY_PROMOTE";
    public static final String TYPE_ABORT = "CANARY_ABORT";

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    /** HTTP header 名：token 字符的保守子集 */
    private static final Pattern HEADER_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9-]{0,63}$");
    private static final int HEADER_VALUE_MAX = 256;

    private final PlatformApplicationMapper apps;
    private final PlatformAppServiceMapper services;
    private final AppReleaseService releases;
    private final AppReleasePipeline pipeline;
    private final MetricsService metrics;
    private final AppVolumeGuard volumeGuard;

    public AppCanaryService(PlatformApplicationMapper apps, PlatformAppServiceMapper services,
                            AppReleaseService releases, AppReleasePipeline pipeline, MetricsService metrics,
                            AppVolumeGuard volumeGuard) {
        this.apps = apps;
        this.services = services;
        this.releases = releases;
        this.pipeline = pipeline;
        this.metrics = metrics;
        this.volumeGuard = volumeGuard;
    }

    /**
     * 当前线上状态 + 凭据：四个操作的公共前置
     *
     * @param app 应用记录
     * @param authorization 授权信息
     * @param plannedLive 计划对应的线上版本号
     * @param live 线上应用快照
     * @param key 灰度服务键
     * @param liveService 服务的线上配置
     */
    private record Ctx(PlatformApplication app, String authorization, int plannedLive, AppSnapshot live,
                       String key, Map<String, Object> liveService) {
    }

    private Ctx ctx(String appId, String serviceKey, String tenantId) {
        // 从租户可访问的应用取得线上发布号，作为提交时的并发校验依据。
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        // 灰度发布沿用本次请求的执行凭据，缺少凭据时不创建执行。
        String authorization = K8sServerGateway.currentAuthorization();
        if (authorization == null || authorization.isBlank()) {
            throw error("当前请求没有可用的凭据");
        }
        // 排除已有运行中的发布，后续以此时读取的线上快照规划灰度。
        releases.requireNoRunningExecution(app.getId());
        int plannedLive = app.getLiveReleaseNo() == null ? 0 : app.getLiveReleaseNo();
        // 只从线上快照查找服务，尚未发布的草稿不能启动灰度。
        AppSnapshot live = releases.liveSnapshot(app);
        Map<String, Object> liveService = serviceKey == null ? null : live.services().get(serviceKey);
        if (liveService == null) {
            throw error("服务 " + serviceKey + " 未上线，不能灰度");
        }
        return new Ctx(app, authorization, plannedLive, live, serviceKey, liveService);
    }

    // ------------------------------------------------------------------ 开始

    /**
     * 开始应用灰度发布。
     *
     * @param req 目标应用、服务及初始灰度配置
     * @param operator 发起灰度发布的用户标识
     * @param tenantId 租户标识
     */
    public Long start(AppCanaryRequest req, String operator, String tenantId) {
        // 先核对应用归属和当前凭据，取得本次灰度所依据的线上版本及服务配置。
        Ctx c = ctx(req.getAppId(), req.getServiceKey(), tenantId);
        if (AppCanary.of(c.liveService) != null) {
            throw error("服务 " + c.key + " 已在灰度中");
        }
        Map<String, Object> stable = c.liveService;
        // 灰度分流依据线上应用的七层网格设置，未发布的设置不参与判断。
        boolean l7 = AppSettings.isL7(c.live.app());
        // 检查稳定版是否为带端口的无状态服务，且存在网格或网关分流入口。
        requireEligible(c.key, stable, l7);
        // 未提交灰度配置时复制稳定版，显式提交的配置走服务表单校验。
        Map<String, Object> desired = req.getDesired() == null ? new LinkedHashMap<>(stable)
                : AppServiceDesired.normalize(req.getDesired());
        if (req.getDesired() != null) {
            volumeGuard.assertAllowed(desired);   // 灰度配置与服务保存使用相同的挂载规则
        }
        // 协议取自稳定版，未指定请求头开关时仅 HTTP 默认启用匹配。
        boolean http = "HTTP".equals(AppServiceDesired.serviceProtocol(stable));
        AppCanary.Header header = null;
        boolean headerOn = req.getHeaderEnabled() == null ? http : req.getHeaderEnabled();
        if (headerOn) {
            header = new AppCanary.Header(
                    blankOr(req.getHeaderName(), AppCanary.DEFAULT_HEADER_NAME),
                    req.getHeaderValue() == null ? AppCanary.DEFAULT_HEADER_VALUE : req.getHeaderValue());
        }
        // 副本和权重缺省时用灰度默认值，外部流量是否参与还取决于网关和七层网格。
        AppCanary.Spec spec = new AppCanary.Spec(desired,
                req.getReplicas() == null ? AppCanary.DEFAULT_REPLICAS : req.getReplicas(),
                req.getWeight() == null ? AppCanary.DEFAULT_WEIGHT : req.getWeight(), header,
                resolveExternal(req.getExternal(), null, stable, l7));
        // 对照稳定版校验暴露方式、服务协议以及灰度权重和副本范围。
        validate(c.key, stable, spec);
        // 将灰度块附到稳定版并创建发布，发起灰度时不改写服务草稿。
        return launch(c, AppCanary.with(stable, spec), TYPE_START,
                noteOr(req.getNote(), "灰度 " + c.key + "：权重 " + spec.weight() + "%"), operator, () -> { });
    }

    // ------------------------------------------------------------------ 调整

    /**
     * 调整应用的灰度配置。
     *
     * @param req 要调整的应用、服务及灰度配置，未提交的调整项沿用当前值
     * @param operator 本次调整的操作人标识
     * @param tenantId 租户标识
     */
    public Long update(AppCanaryRequest req, String operator, String tenantId) {
        // 从当前线上版本重新取得目标服务和执行凭据。
        Ctx c = ctx(req.getAppId(), req.getServiceKey(), tenantId);
        // 必须已存在灰度配置，未提交的调整项从该配置继承。
        AppCanary.Spec cur = requireInCanary(c);
        // 从线上服务剥离灰度块，保留稳定版作为本次调整的校验基线。
        Map<String, Object> stable = AppCanary.without(c.liveService);
        // 未提交新配置时保留现有灰度版本，避免只调权重时重置镜像。
        Map<String, Object> desired = req.getDesired() == null ? cur.desired()
                : AppServiceDesired.normalize(req.getDesired());
        if (req.getDesired() != null) {
            // 显式提交的灰度服务配置也必须满足卷挂载权限要求。
            volumeGuard.assertAllowed(desired);
        }
        // 显式关闭请求头匹配优先于同次提交的名称和值。未传开关和匹配字段时沿用当前配置。
        AppCanary.Header header = cur.header();
        if (Boolean.FALSE.equals(req.getHeaderEnabled())) {
            header = null;
        } else if (Boolean.TRUE.equals(req.getHeaderEnabled()) || req.getHeaderName() != null
                || req.getHeaderValue() != null) {
            String name = req.getHeaderName() != null ? req.getHeaderName()
                    : header != null ? header.name() : AppCanary.DEFAULT_HEADER_NAME;
            String value = req.getHeaderValue() != null ? req.getHeaderValue()
                    : header != null ? header.value() : AppCanary.DEFAULT_HEADER_VALUE;
            header = new AppCanary.Header(blankOr(name, AppCanary.DEFAULT_HEADER_NAME), value);
        }
        // 逐项保留未调整的副本和权重，结合现有外部分流选择重新判断可用入口。
        AppCanary.Spec spec = new AppCanary.Spec(desired,
                req.getReplicas() == null ? cur.replicas() : req.getReplicas(),
                req.getWeight() == null ? cur.weight() : req.getWeight(), header,
                resolveExternal(req.getExternal(), cur.external(), stable, AppSettings.isL7(c.live.app())));
        // 合并后的灰度参数仍需与稳定版的协议和暴露方式一致。
        validate(c.key, stable, spec);
        // 替换线上服务中的灰度块并创建调整发布，其他服务仍使用线上配置。
        return launch(c, AppCanary.with(stable, spec), TYPE_UPDATE,
                noteOr(req.getNote(), "调整灰度 " + c.key + "：权重 " + spec.weight() + "%"), operator, () -> { });
    }

    // ------------------------------------------------------------------ 全量

    /** 灰度版本成为新的 stable：快照里服务 = canary desired（去掉灰度块），台账写成 canary desired */
    public Long promote(String appId, String serviceKey, String note, String operator, String tenantId) {
        // 按租户和服务键取得当前线上版本，晋升只针对其中的灰度服务。
        Ctx c = ctx(appId, serviceKey, tenantId);
        // 确认线上仍处于灰度中，取得将成为稳定版的服务配置。
        AppCanary.Spec cur = requireInCanary(c);
        // 从灰度配置去掉分流信息，生成新的稳定版配置。
        Map<String, Object> next = AppCanary.without(cur.desired());
        // 取得待同步的服务草稿及其版本，缺少记录时不发起晋升。
        PlatformAppService row = requireRow(c);
        // 以灰度版发起全量发布，并在发布事务内同步服务草稿。
        return launch(c, next, TYPE_PROMOTE, noteOr(note, "全量 " + c.key), operator,
                () -> writeRow(row, next));
    }

    // ------------------------------------------------------------------ 回退

    /**
     * 回到灰度开始前：快照里服务 = 线上 stable（去掉灰度块）；台账若已被改成别的（例如全量失败后台账已是 canary 配置）
     * 就写回 stable，回退后不残留待发布改动。
     */
    public Long abort(String appId, String serviceKey, String note, String operator, String tenantId) {
        // 根据本次调用身份加载线上配置，回退目标取自当前稳定版。
        Ctx c = ctx(appId, serviceKey, tenantId);
        // 没有进行中的灰度时拒绝回退，避免提交无效发布。
        requireInCanary(c);
        // 从线上配置移除灰度块，恢复仅由稳定版承接流量的配置。
        Map<String, Object> stable = AppCanary.without(c.liveService);
        // 查询当前草稿，确认是否需要同步撤销此前晋升写入的内容。
        PlatformAppService row = services.selectByKey(c.app.getId(), c.key);
        // 按发布差异规则比较草稿和稳定版，相同或没有草稿时无需写回。
        boolean rewrite = row != null && !AppPending.changedFields(parse(row.getDesiredJson()), stable).isEmpty();
        // 提交回退发布，只有存在差异的草稿才在事务内恢复为稳定版。
        return launch(c, stable, TYPE_ABORT, noteOr(note, "回退灰度 " + c.key), operator, () -> {
            if (rewrite) {
                writeRow(row, stable);
            }
        });
    }

    // ------------------------------------------------------------------ 指标

    private static final List<String> WINDOWS = List.of("5m", "15m", "1h");
    private static final String DEFAULT_WINDOW = "15m";

    /**
     * 两个版本的指标，按来源分组（见 docs/development/application-release.md §1.8）：L7 网格时有「内部调用」（reporter=waypoint），
     * 有网关暴露时有「网关进来」（reporter=source）。只读，不需要凭据与执行锁。时间窗只收 5m / 15m / 1h，其他按 15m。
     */
    public AppCanaryMetricsView metrics(String appId, String serviceKey, String window, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        AppSnapshot live = releases.liveSnapshot(app);
        Map<String, Object> liveService = live.services().get(serviceKey);
        if (AppCanary.of(liveService) == null) {
            throw error("服务 " + serviceKey + " 不在灰度中");
        }
        String w = WINDOWS.contains(window) ? window : DEFAULT_WINDOW;
        // 从线上服务确定协议，后续区分 TCP 和 HTTP 的对比指标。
        String protocol = AppServiceDesired.serviceProtocol(liveService);
        // 用原服务键生成稳定版工作负载名，与线上渲染命名保持一致。
        String stableWl = AppObjectNames.objectName(app.getSlug(), serviceKey);
        // 灰度版先派生独立节点键，避免混入稳定版的监控样本。
        String canaryWl = AppObjectNames.objectName(app.getSlug(), AppCanary.nodeKey(serviceKey));
        Function<String, AppCanaryMetricsView.Group> group = reporter -> {
            // 同一来源按相同时间窗口查询两个工作负载，结果分别归到稳定版和灰度版。
            Map<String, Map<String, Double>> m = metrics.canaryCompare(app.getClusterId(), app.getNamespace(),
                    stableWl, canaryWl, w, "TCP".equals(protocol), reporter);
            return new AppCanaryMetricsView.Group(m.getOrDefault("stable", Map.of()), m.getOrDefault("canary", Map.of()));
        };
        // 只有线上启用七层网格时才查询 waypoint 上报的内部流量。
        AppCanaryMetricsView.Group internal = AppSettings.isL7(live.app())
                ? group.apply(MetricsService.REPORTER_WAYPOINT) : null;
        // 只有配有网关入口的服务才查询网关上报的外部流量。
        AppCanaryMetricsView.Group external = AppServiceDesired.gatewayProtocol(liveService) != null
                ? group.apply(MetricsService.REPORTER_GATEWAY) : null;
        return new AppCanaryMetricsView(w, protocol, internal, external);
    }

    // ------------------------------------------------------------------ 内部

    private Long launch(Ctx c, Map<String, Object> service, String type, String note, String operator,
                        Runnable writes) {
        // 从线上快照只替换目标服务，其他服务、依赖和应用设置继续使用线上版本，避免带入未发布的编辑。
        Map<String, Map<String, Object>> services = new TreeMap<>(c.live.services());
        services.put(c.key, service);
        AppSnapshot next = new AppSnapshot(services, c.live.dependencies(), c.live.app());
        // 用仅替换了目标服务的完整快照执行发布前校验。
        List<String> problems = pipeline.validate(c.app, next);
        if (!problems.isEmpty()) {
            throw error(String.join("；", problems));
        }
        // 复用发布事务校验线上版本，并执行晋升或回退附带的草稿写入。
        return releases.launch(c.app, c.authorization, c.plannedLive, next.toJson(), type, null, note, operator,
                writes);
    }

    /**
     * 能灰度的服务：（应用线上设置为 L7 网格 或 网关暴露）+ 无状态（与 chart 选 StatefulSet 的判据一致：persistenceEnabled）。
     * L7 时集群内调用分流；非 L7 只分网关流量（入口灰度）。
     */
    private static void requireEligible(String key, Map<String, Object> stable, boolean l7) {
        if (AppServiceDesired.port(stable) == null) {
            // 后台进程没有 Service：网格路由挂不上、网关也没暴露，灰度版本收不到任何流量（见 docs/development/application-release.md §1.8）
            throw error("服务 " + key + " 没有端口（后台进程），不能灰度");
        }
        if (!l7 &&AppServiceDesired.gatewayProtocol(stable) == null) {
            throw error("服务 " + key + " 不能灰度：应用未开启 L7 网格（内部调用分流需要），服务也没有网关暴露");
        }
        if (stateful(stable)) {
            throw error("服务 " + key + " 是有状态服务（开启了持久化），不能灰度");
        }
    }

    /**
     * 网关流量是否参与：无网关暴露恒 false；有网关暴露取请求值、再取当前值、再默认 true；
     * 非 L7 时只能为 true（否则没有任何流量分到灰度版本）。
     */
    static boolean resolveExternal(Boolean requested, Boolean current, Map<String, Object> stable, boolean l7) {
        if (AppServiceDesired.gatewayProtocol(stable) == null) {
            return false;
        }
        boolean external = requested != null ? requested : current == null || current;
        if (!external && !l7) {
            throw error("应用未开启 L7 网格时外部流量必须参与灰度（否则没有任何流量分到灰度版本）");
        }
        return external;
    }

    /** 校验灰度发布的配置约束。 */
    private static void validate(String key, Map<String, Object> stable, AppCanary.Spec spec) {
        Map<String, Object> d = spec.desired();
        if (!Objects.equals(AppServiceDesired.port(d), AppServiceDesired.port(stable))) {
            throw error("灰度版本的端口必须与线上一致");
        }
        if (!Objects.equals(d.get("expose"), stable.get("expose"))) {
            throw error("灰度版本的暴露方式必须与线上一致");
        }
        if (!Objects.equals(d.get("gatewayPathPrefix"), stable.get("gatewayPathPrefix"))) {
            throw error("灰度版本的网关 HTTPS 路径前缀必须与线上一致");
        }
        if (!AppServiceDesired.kindOf(d).equals(AppServiceDesired.kindOf(stable)) || stateful(d)) {
            throw error("灰度版本的服务类型必须与线上一致（无状态服务）");
        }
        if (!AppServiceDesired.serviceProtocol(d).equals(AppServiceDesired.serviceProtocol(stable))) {
            throw error("灰度版本的协议必须与线上一致（HTTP / TCP）");
        }
        if (spec.weight() < 0 || spec.weight() > 100) {
            throw error("灰度权重须为 0-100 的整数");
        }
        if (spec.replicas() < 1 || spec.replicas() > 100) {
            throw error("灰度副本数须为 1-100");
        }
        if (spec.header() != null) {
            if (!"HTTP".equals(AppServiceDesired.serviceProtocol(stable))) {
                throw error("服务 " + key + " 是 TCP 服务，不支持 header 直达");
            }
            if (!HEADER_NAME.matcher(spec.header().name()).matches()) {
                throw error("header 名只能含字母、数字、连字符（至多 64 位）");
            }
            if (spec.header().value().length() > HEADER_VALUE_MAX) {
                throw error("header 值过长（至多 " + HEADER_VALUE_MAX + " 字符）");
            }
        }
    }

    private static boolean stateful(Map<String, Object> desired) {
        return Boolean.TRUE.equals(desired.get("persistenceEnabled"));
    }

    private static AppCanary.Spec requireInCanary(Ctx c) {
        AppCanary.Spec spec = AppCanary.of(c.liveService);
        if (spec == null) {
            throw error("服务 " + c.key + " 不在灰度中");
        }
        return spec;
    }

    private PlatformAppService requireRow(Ctx c) {
        PlatformAppService row = services.selectByKey(c.app.getId(), c.key);
        if (row == null) {
            throw error("服务 " + c.key + " 的配置不存在");
        }
        return row;
    }

    private void writeRow(PlatformAppService row, Map<String, Object> desired) {
        row.setDesiredJson(JSON.writeValueAsString(desired));
        if (services.updateWithVersion(row) == 0) {
            throw error("配置冲突：服务 " + row.getServiceKey() + " 已被他人修改，请刷新后重试");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) {
        return json == null || json.isBlank() ? Map.of() : JSON.readValue(json, Map.class);
    }

    private static String blankOr(String s, String dflt) {
        return s == null || s.isBlank() ? dflt : s.trim();
    }

    private static String noteOr(String note, String dflt) {
        return note == null || note.isBlank() ? dflt : note;
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}

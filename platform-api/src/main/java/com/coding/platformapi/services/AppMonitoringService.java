package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppObjectNames;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.metrics.AppMonitorQueries;
import com.coding.platformapi.metrics.ThanosQueryClient;
import com.coding.platformapi.metrics.model.PromResult;
import com.coding.platformapi.middleware.MiddlewareCatalog;
import com.coding.platformapi.services.overview.OverviewPermissions;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 汇总应用、发布及关联依赖的监控信息。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppMonitoringService {
    /**
     * 单个监控采样点的时间和值。
     *
     * @param ts 采样时间戳
     * @param value 指标值
     */
    @Schema(description = "监控时间序列中的单个采样点")
    public record Point(
            @Schema(description = "采样时间戳") long ts,
            @Schema(description = "指标值") double value) {}
    /**
     * 在监控时间线上标记发布版本。
     *
     * @param releaseNo 发布版本号
     * @param ts 发布时间戳
     */
    @Schema(description = "监控时间线上的应用发布标记")
    public record Marker(
            @Schema(description = "发布版本号") int releaseNo,
            @Schema(description = "发布时间戳") long ts) {}
    /**
     * 工作负载与指标的标签组合。
     *
     * @param workload 工作负载标签
     * @param metric 指标名
     */
    public record Labels(String workload, String metric) {}
    /**
     * 监控查询中区分服务、灰度版本及入口的工作负载信息。
     *
     * @param key 服务键
     * @param name 工作负载名称
     * @param canary 是否为灰度版本
     * @param http 是否使用 HTTP
     * @param ingress 是否配置入口
     */
    @Schema(name = "AppMonitoringWorkload", description = "监控查询中的服务工作负载及灰度与入口信息")
    public record Workload(
            @Schema(description = "服务键") String key,
            @Schema(description = "工作负载名称") String name,
            @Schema(description = "是否为灰度版本") boolean canary,
            @Schema(description = "是否使用 HTTP") boolean http,
            @Schema(description = "是否配置入口") boolean ingress) {}
    /**
     * 监控指标的展示名称、单位和判定信息。
     *
     * @param key 指标键
     * @param label 指标显示名称
     * @param unit 指标单位
     * @param kind 指标类别
     * @param goodWhenNonZero 非零值是否表示正常
     */
    @Schema(description = "应用监控指标的名称、单位与判定方式")
    public record Definition(
            @Schema(description = "指标键") String key,
            @Schema(description = "指标显示名称") String label,
            @Schema(description = "指标单位") String unit,
            @Schema(description = "指标类别") String kind,
            @Schema(description = "非零值是否表示正常") boolean goodWhenNonZero) {}
    /**
     * 关联依赖实例的状态和指标。
     *
     * @param key 依赖键
     * @param status 依赖状态
     * @param instanceId 关联实例标识
     * @param metrics 依赖监控指标
     */
    @Schema(name = "AppMonitoringDependency", description = "应用依赖实例的状态和监控指标")
    public record Dependency(
            @Schema(description = "依赖键") String key,
            @Schema(description = "依赖状态") String status,
            @Schema(description = "关联实例标识") String instanceId,
            @Schema(description = "依赖监控指标") List<Definition> metrics) {}
    /**
     * 指定时间区间内的工作负载监控数据和发布信息。
     *
     * @param start 查询起始时间
     * @param end 查询结束时间
     * @param step 采样步长
     * @param workloads 工作负载列表
     * @param releases 发布标记
     * @param objects 关联资源对象
     * @param dependencies 依赖监控信息
     * @param data 指标时间序列
     * @param issues 查询异常信息
     */
    @Schema(name = "AppMonitoringView", description = "指定时间范围内的应用监控数据与发布标记")
    public record View(
            @Schema(description = "查询起始时间") long start,
            @Schema(description = "查询结束时间") long end,
            @Schema(description = "采样步长") int step,
            @Schema(description = "工作负载列表") List<Workload> workloads,
            @Schema(description = "发布标记") List<Marker> releases,
            @Schema(description = "关联资源对象") List<AppObjectRefDTO> objects,
            @Schema(description = "依赖监控信息") List<Dependency> dependencies,
            @Schema(description = "指标时间序列") Map<String, Map<String, List<Point>>> data,
            @Schema(description = "查询异常信息") List<String> issues) {}
    private final PlatformApplicationMapper apps;
    private final PlatformAppReleaseMapper releases;
    private final PlatformAppDependencyMapper dependencies;
    private final PlatformMiddlewareInstanceMapper instances;
    private final PlatformTenantNamespaceMapper namespaces;
    private final K8sClusterMapper clusters;
    private final OverviewPermissions permissions;
    private final ThanosQueryClient thanos;
    private final MiddlewareService middleware;
    private final MiddlewareCatalog catalog;
    private static final Map<String,List<String>> DEPENDENCY_METRICS = Map.of(
            "redis", List.of("up","commands","memory"), "mysql", List.of("up","qps","connections"),
            "postgresql", List.of("up","xact","connections"), "kafka", List.of("messages_in","urp","offline"),
            "elasticsearch", List.of("health","unassigned","search"), "rabbitmq", List.of("ready","unacked","alarms"),
            "nacos", List.of("heap","http","http_rt"), "milvus", List.of("req","latency","insert_rows"));

    /**
     * 按时间范围查询应用监控数据。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     * @param hours 以当前时间为终点的查询时长，仅支持 1、6 或 24 小时
     */
    public View monitor(String appId, String tenantId, int hours) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        if (hours != 1 && hours != 6 && hours != 24) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "监控时间窗仅支持 1、6 或 24 小时");
        }
        if (tenantId != null && namespaces.selectByTenantClusterNs(tenantId, app.getClusterId(), app.getNamespace()) == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无权查看此命名空间");
        }
        K8sCluster cluster = clusters.selectByPrimaryKey(app.getClusterId());
        if (cluster == null || cluster.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        }
        long end = Instant.now().getEpochSecond();
        long start = end - hours * 3600L;
        List<Marker> markers = releases.monitorMarkers(appId, new Date(start * 1000), new Date(end * 1000)).stream()
                .map(r -> new Marker(r.getReleaseNo(), r.getCreatedAt().getTime() / 1000)).toList();
        PlatformAppRelease live =
                app.getLiveReleaseNo() == null || app.getLiveReleaseNo() == 0 ? null : releases.selectByNo(appId, app.getLiveReleaseNo());
        ArrayList<Workload> workloads = new ArrayList<Workload>();
        if (live != null) {
            AppSnapshot.parse(live.getSnapshotJson()).services().forEach((key, spec) -> {
                boolean http = "SERVICE".equals(AppServiceDesired.kindOf(spec)) && "HTTP".equals(AppServiceDesired.serviceProtocol(spec));
                boolean ingress = AppServiceDesired.EXPOSE_GATEWAY_HTTP.equals(spec.get("expose"))
                        || AppServiceDesired.EXPOSE_GATEWAY_HTTPS.equals(spec.get("expose"));
                // 按发布时的命名规则登记稳定版工作负载，作为监控查询的目标。
                workloads.add(new Workload(key, AppObjectNames.objectName(app.getSlug(), key), false, http, ingress));
                if (AppCanary.of(spec) != null) {
                    // 灰度版本使用独立对象名查询，结果仍关联到同一个服务键。
                    workloads.add(new Workload(key, AppObjectNames.objectName(app.getSlug(), AppCanary.nodeKey(key)), true, http, ingress));
                }
            });
        }
        List<AppObjectRefDTO> objects =
                live == null ? List.<AppObjectRefDTO>of() : AppReleaseService.parseObjects(live.getObjectsJson());
        View view = new View(start, end, hours * 30, workloads, markers, objects, new ArrayList<>(), new LinkedHashMap<>(), new ArrayList<>());
        String clusterName = cluster.getClusterName();
        // Thanos 使用集群名称作为外部标签。同名集群的时序无法按平台 cluster_id 拆分。
        if (clusters.hasOverlappingMetricName(app.getClusterId(), clusterName, new Date(start * 1000))) {
            view.issues().add("时间窗内有多个集群使用相同的 cluster_name 指标标签，无法归属指标。请核对集群名称与采集配置。");
            for (PlatformAppDependency dep : dependencies.selectByApp(appId)) {
                String status = "EXTERNAL".equals(dep.getType()) ? "EXTERNAL" : "AMBIGUOUS_CLUSTER";
                view.dependencies().add(new Dependency(dep.getDepKey(), status, null, List.of()));
            }
            return view;
        }
        String ns = app.getNamespace();
        List<String> names = workloads.stream().map(Workload::name).toList();
        if (!names.isEmpty()) {
            if (permissions.has("tenant:workload:get")) {
                // 按工作负载查询 CPU、内存和副本变化，使用区间模式保留趋势。
                read(view, AppMonitorQueries.resources(clusterName, ns, names, hours * 3600, false), false, "资源指标");
                // 重启数按整个时间窗口计算增量，在区间终点查询一次。
                read(view, AppMonitorQueries.resources(clusterName, ns, names, hours * 3600, true), true, "窗口重启数");
            } else {
                view.issues().add("当前角色没有工作负载资源指标权限");
            }
            List<String> http = workloads.stream().filter(Workload::http).map(Workload::name).toList();
            if (!http.isEmpty()) {
                // 只把 HTTP 服务的工作负载名传给内部请求指标查询。
                read(view, AppMonitorQueries.http(clusterName, ns, http, false), false, "服务 HTTP 指标");
            }
            List<String> ingress = workloads.stream().filter(Workload::ingress).map(Workload::name).toList();
            if (!ingress.isEmpty()) {
                // 将带 HTTP 或 HTTPS 网关入口的服务单独汇总，使用入口流量的统计维度。
                read(view, AppMonitorQueries.http(clusterName, ns, ingress, true), false, "应用入口指标");
            }
        }
        // 依赖指标另行核对实例权限和产品支持情况，不与服务工作负载混查。
        loadDependencies(app, tenantId, clusterName, view);
        return view;
    }

    /** 批量读取应用监控关联的依赖。 */
    private void loadDependencies(PlatformApplication app, String tenantId, String clusterName, View view) {
        boolean allowed = permissions.has(OverviewPermissions.MIDDLEWARE_READ);
        ArrayList<String> queries = new ArrayList<String>();
        LinkedHashMap<String, Dependency> known = new LinkedHashMap<String, Dependency>();
        // 同一应用的依赖共享 20 秒的发现时限。超时后仍可复用已查过的实例结果。
        long discoveryDeadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        for (PlatformAppDependency dep : dependencies.selectByApp(app.getId())) {
            String id = dep.getInstanceId();
            Dependency row;
            if ("EXTERNAL".equals(dep.getType())) {
                row = new Dependency(dep.getDepKey(), "EXTERNAL", null, List.of());
            }
            else if (!allowed) {
                row = new Dependency(dep.getDepKey(), "FORBIDDEN", null, List.of());
            }
            else if (known.containsKey(id)) {
                Dependency cached = known.get(id);
                row = new Dependency(dep.getDepKey(), cached.status(), cached.instanceId(), cached.metrics());
            } else if (System.nanoTime() > discoveryDeadline) {
                row = new Dependency(dep.getDepKey(), "TIMEOUT", null, List.of());
            } else {
                try {
                    row = dependency(app, tenantId, clusterName, dep, queries);
                } catch (RuntimeException e) {
                    log.warn("应用 {} 依赖 {} 的指标目标查询失败，异常类型={}",
                            app.getId(), dep.getDepKey(), e.getClass().getSimpleName());
                    row = new Dependency(dep.getDepKey(), "FAILED", null, List.of());
                }
                known.put(id, row);
            }
            view.dependencies().add(row);
        }
        if (!queries.isEmpty()) {
            read(view, String.join(" or ", queries), false, "依赖指标");
        }
    }

    private Dependency dependency(PlatformApplication app, String tenantId, String clusterName, PlatformAppDependency dep, List<String> queries) {
        PlatformMiddlewareInstance instance =
                dep.getInstanceId() == null ? null : instances.selectByPrimaryKey(dep.getInstanceId());
        if (instance == null || instance.getDeletedAt() != null || !Objects.equals(instance.getTenantId(), app.getTenantId())
                || !Objects.equals(instance.getClusterId(), app.getClusterId())) {
            return new Dependency(dep.getDepKey(), "UNAVAILABLE", null, List.of());
        }
        // 租户跨命名空间查看依赖时，还要核对依赖所在空间的分配记录。
        if (tenantId != null && !Objects.equals(instance.getNamespace(), app.getNamespace())
                && namespaces.selectByTenantClusterNs(tenantId, app.getClusterId(), instance.getNamespace()) == null) {
            return new Dependency(dep.getDepKey(), "FORBIDDEN", null, List.of());
        }
        if (!Boolean.TRUE.equals(AppSnapshot.parseMap(instance.getSpecJson()).get("metricsEnabled"))) {
            return new Dependency(dep.getDepKey(), "DISABLED", null, List.of());
        }
        List<String> pods = middleware.podNames(instance, true);
        if (pods.isEmpty()) {
            return new Dependency(dep.getDepKey(), "NO_PODS", null, List.of());
        }
        ArrayList<Definition> definitions = new ArrayList<Definition>();
        List<String> selected = DEPENDENCY_METRICS.getOrDefault(instance.getCode(), List.of());
        for (MiddlewareCatalog.MetricDef def : catalog.require(instance.getCode()).metrics().stream().filter(d -> selected.contains(d.key())).toList()) {
            boolean esHealth = "elasticsearch".equals(instance.getCode()) && "health".equals(def.key());
            String expr = esHealth ? AppMonitorQueries.elasticsearchHealth(clusterName, instance.getNamespace(), pods)
                    : String.format(def.query(), AppMonitorQueries.literal(clusterName),
                    AppMonitorQueries.literal(instance.getNamespace()), AppMonitorQueries.names(pods));
            definitions.add(new Definition(def.key(), def.label(), esHealth ? "" : def.unit(), def.kind().name(), def.goodWhenNonZero()));
            // 内层标签标识产品指标，外层标签标识应用依赖，合并查询后按两者还原结果。
            queries.add(AppMonitorQueries.tagged(AppMonitorQueries.tagged(expr, "metric", def.key()), "workload", "dep:" + instance.getId()));
        }
        return new Dependency(dep.getDepKey(), definitions.isEmpty() ? "UNSUPPORTED" : "ENABLED", instance.getId(), definitions);
    }

    private void read(View view, String sql, boolean instant, String source) {
        try {
            List<PromResult<Labels>> rows =
                    thanos.monitor(sql, view.start(), view.end(), view.step(), instant, Labels.class);
            for (PromResult<Labels> row : rows) {
                // 任一序列解析异常时结束本次查询，保留已经完整写入的序列。
                collectSeries(view, row, instant);
            }
        } catch (RuntimeException e) {
            log.warn("读取应用监控指标失败：{}，异常类型={}", source, e.getClass().getSimpleName());
            view.issues().add(source + "查询失败");
        }
    }

    /** 即时查询优先使用单值。整条序列转换完成后才替换同名指标。 */
    private static void collectSeries(View view, PromResult<Labels> row, boolean instant) {
        Labels labels = row.getMetric();
        if (labels == null || labels.metric() == null) {
            return;
        }
        Map<String, List<Point>> series =
                view.data().computeIfAbsent(Objects.requireNonNullElse(labels.workload(), "@app"), k -> new LinkedHashMap<>());
        List<List<String>> samples =
                instant && row.getValue() != null ? List.of(row.getValue()) : row.getValues();
        if (samples == null) {
            return;
        }
        ArrayList<Point> points = new ArrayList<Point>();
        for (List<String> pair : samples) {
            if (pair.size() < 2) {
                continue;
            }
            double ts = Double.parseDouble(pair.get(0));
            double value = Double.parseDouble(pair.get(1));
            if (Double.isFinite(ts) && Double.isFinite(value)) {
                points.add(new Point((long) ts, value));
            }
        }
        series.put(labels.metric(), points);
    }
}

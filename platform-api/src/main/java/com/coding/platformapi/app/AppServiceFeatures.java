package com.coding.platformapi.app;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 服务期望配置里「依赖集群组件」的功能 → 组件功能旗标码（{@code ClusterComponentService.flags} 的 key）。纯函数。
 *
 * <p>只有让功能<b>生效</b>的取值才算开启：网格的「跟随」与 {@code none} 不需要任何组件（没装 Istio 时无害），
 * 任何时候都可设 —— 与 {@code ComponentFeatureGuard.opensAmbient} 同口径。
 */
public final class AppServiceFeatures {

    public static final String HPA = "hpa-resource-metrics";
    public static final String SERVICE_MONITOR = "servicemonitor";
    public static final String OTEL_COLLECTION = "otel-collection";
    public static final String OTEL_LOGS = "otel-logs";
    public static final String AMBIENT_MESH = "ambient-mesh";
    /** 网关端口池暴露：HTTPRoute / TCPRoute + ListenerSet（Istio 组件的 routes 旗标） */
    public static final String ROUTES = "routes";

    /** 旗标码 → 人读的功能名（报错与警告用） */
    public static final Map<String, String> LABELS = Map.of(
            HPA, "自动扩缩容",
            SERVICE_MONITOR, "指标采集",
            OTEL_COLLECTION, "链路追踪 / 应用日志接入",
            OTEL_LOGS, "日志采集",
            AMBIENT_MESH, "服务网格",
            ROUTES, "网关暴露");

    private AppServiceFeatures() {
    }

    /** 当前配置下生效中的功能需要哪些旗标 */
    public static Set<String> required(Map<String, Object> desired) {
        Set<String> out = new LinkedHashSet<>();
        if (desired == null) {
            return out;
        }
        if (Boolean.TRUE.equals(desired.get("autoscalingEnabled"))) {
            out.add(HPA);
        }
        if (desired.get("port") != null && Boolean.TRUE.equals(desired.get("metricsEnabled"))) {
            out.add(SERVICE_MONITOR);
        }
        // 以未接入观测为基线，分别判定当前配置需要的采集和日志能力。
        addOtel(out, OtelInjection.Usage.OFF, otelUsage(desired));
        if ("ambient".equals(dataplaneMode(desired)) || waypointName(desired) != null) {
            out.add(AMBIENT_MESH);
        }
        if (desired.get("port") != null && AppServiceDesired.gatewayProtocol(desired) != null) {
            out.add(ROUTES);
        }
        return out;
    }

    /** 共享旗标的功能分别比较，避免旧功能掩盖新开启的功能。 */
    public static Set<String> newlyEnabled(Map<String, Object> before, Map<String, Object> after) {
        // 从目标配置的全部依赖出发，缺少对比基线时直接使用这份集合。
        Set<String> out = new LinkedHashSet<>(required(after));
        if (before == null || after == null) {
            return out;
        }
        // 排除修改前已依赖的组件，再单独核对共用组件的功能变化。
        out.removeAll(required(before));
        // 按采集方式比较前后配置，避免已有采集能力掩盖本次新开的日志功能。
        addOtel(out, otelUsage(before), otelUsage(after));
        // 切换到具体的 waypoint 或新启用 ambient 时，都要重新校验网格能力。
        String wp = waypointName(after);
        if ((wp != null && !wp.equals(waypointName(before)))
                || ("ambient".equals(dataplaneMode(after)) && !"ambient".equals(dataplaneMode(before)))) {
            out.add(AMBIENT_MESH);
        }
        // 即使服务之前已使用路由，切换网关协议时也要重新检查路由能力。
        String protocol = AppServiceDesired.gatewayProtocol(after);
        if (after.get("port") != null && protocol != null && !protocol.equals(AppServiceDesired.gatewayProtocol(before))) {
            out.add(ROUTES);
        }
        return out;
    }

    private static OtelInjection.Usage otelUsage(Map<String, Object> desired) {
        if (!(desired.get("otel") instanceof Map<?, ?> otel)) {
            return OtelInjection.Usage.OFF;
        }
        boolean logs = Boolean.TRUE.equals(otel.get("logs"));
        boolean file = logs && OtelInjection.LOG_MODE_FILE.equals(otel.get("logMode"));
        return new OtelInjection.Usage(Boolean.TRUE.equals(otel.get("tracing")), logs && !file, file);
    }

    private static void addOtel(Set<String> out, OtelInjection.Usage before, OtelInjection.Usage after) {
        if (after.startsCollection(before)) {
            out.add(OTEL_COLLECTION);
        }
        if (after.startsLogs(before)) {
            out.add(OTEL_LOGS);
        }
    }

    /** 具体的 waypoint 名；跟随 / none 返回 null */
    public static String waypointName(Map<String, Object> desired) {
        if (desired != null && desired.get("mesh") instanceof Map<?, ?> mesh && mesh.get("useWaypoint") != null) {
            String v = String.valueOf(mesh.get("useWaypoint")).trim();
            return v.isEmpty() || Objects.equals(v, "none") ? null : v;
        }
        return null;
    }

    private static String dataplaneMode(Map<String, Object> desired) {
        return desired.get("mesh") instanceof Map<?, ?> mesh && mesh.get("dataplaneMode") != null
                ? String.valueOf(mesh.get("dataplaneMode")) : null;
    }
}

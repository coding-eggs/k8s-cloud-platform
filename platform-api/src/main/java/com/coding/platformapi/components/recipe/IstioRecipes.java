package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.HboneWindows;
import com.coding.platformapi.components.IngressPortPool;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.recipe.RecipeDefinition.field;
import static com.coding.platformapi.components.recipe.RecipeDefinition.resources;

/** Istio Ambient 的六个发布步骤及控制面、入口网关和 HBONE 表单。 */
public final class IstioRecipes {
    private IstioRecipes() {
    }

    /** 控制面、数据面和入口作为同一组件安装，入口端口和传输窗口仍可编辑。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, ISTIO_RELEASES)
                        .supportedActions(ComponentRecipe.STANDARD_ACTIONS)
                        .build(),
                field("replicaCount", "副本数", "控制面（istiod）"),
                field("autoscaleEnabled", "自动扩缩容", "控制面（istiod）"),
                field("resources", "资源限制", "控制面（istiod）"),
                field("service.type", "Service 类型", "对外入口（external-gateway）", "LoadBalancer", "NodePort", "ClusterIP"),
                field("service.ports", "端口列表", "对外入口（external-gateway）"),
                field(IngressPortPool.KEY, "应用端口池", "对外入口（external-gateway）"),
                field(HboneWindows.ISTIOD_STREAM_KEY, "单个请求的缓冲上限", HboneWindows.ENVOY_GROUP),
                field(HboneWindows.ISTIOD_CONNECTION_KEY, "整条连接的缓冲上限", HboneWindows.ENVOY_GROUP),
                field(HboneWindows.ZTUNNEL_STREAMS_KEY, "每条连接最多同时承载的请求数", HboneWindows.ZTUNNEL_GROUP),
                field(HboneWindows.ZTUNNEL_STREAM_KEY, "单个请求的缓冲上限", HboneWindows.ZTUNNEL_GROUP),
                field(HboneWindows.ZTUNNEL_CONNECTION_KEY, "整条连接的缓冲上限", HboneWindows.ZTUNNEL_GROUP));
    }

    /** istiod 可编辑项：副本 / 扩缩容 / 资源 + 网关与 waypoint 的 HBONE 窗口（有序：表单按此排列） */
    private static Map<String, Object> istiodEditable() {
        Map<String, Object> editable = new LinkedHashMap<>();
        editable.put("replicaCount", 1);
        editable.put("autoscaleEnabled", true);
        editable.put("resources", resources("100m", "256Mi", "1", "1Gi"));
        // HBONE 窗口（作用于 waypoint 与入口 gateway 的 connect_originate）：Envoy 在客户端中断下载后
        // 不关 CONNECT 流、挂满 1 小时 idle timeout（istio/istio#62641、#60074），每条泄漏流钉住一个流窗口；
        // Envoy 默认窗口下几次中断就卡死整条连接（2026-11-12 实测：movie 看视频一会儿全站不可访问）。
        // 流窗口压到 1MiB、连接窗口放到 256MiB：泄漏仍在但挤不死别的请求。上游修复进版后可调回。
        // env 值必须是字符串：chart 写成 value: "{{ $val }}"，数字会被 Helm 渲染成 1.048576e+06
        editable.put(HboneWindows.ISTIOD_STREAM_KEY, String.valueOf(HboneWindows.MIB));
        editable.put(HboneWindows.ISTIOD_CONNECTION_KEY, String.valueOf(256 * HboneWindows.MIB));
        return editable;
    }

    /** ztunnel 可编辑项：每连接流数 / 流窗口 / 连接窗口（有序；env 值必须是字符串，原因同上） */
    private static Map<String, Object> ztunnelEditable() {
        Map<String, Object> editable = new LinkedHashMap<>();
        editable.put(HboneWindows.ZTUNNEL_STREAMS_KEY, "16");
        editable.put(HboneWindows.ZTUNNEL_STREAM_KEY, String.valueOf(4 * HboneWindows.MIB));
        editable.put(HboneWindows.ZTUNNEL_CONNECTION_KEY, String.valueOf(128 * HboneWindows.MIB));
        return editable;
    }

    /**
     * 对外入口端口表：一行同时描述 **Service 端口** 与 **Gateway listener**。
     *
     * <ul>
     *   <li>{@code port}/{@code targetPort}：Service 映射；listener 的端口取 targetPort（Envoy 实际监听端口）；</li>
     *   <li>{@code listener}：Gateway listener 协议（HTTP/HTTPS/TLS/TCP/UDP）；空 = 仅 Service（如 15021 status-port）；</li>
     *   <li>{@code tlsSecret}：HTTPS(Terminate) 用；TLS 是 Passthrough，不需要证书。</li>
     * </ul>
     *
     * <p>写进 editableValues 而不是留给 chart 默认值：Helm 的 list 是整体替换，
     * 平台显式声明整组端口后，用户在表单里增删端口才有确定语义（2026-10-20 用户要求做成表单）。
     * 默认 443 用 TLS Passthrough（无证书即可生效）；要终止 TLS，把监听协议改成 HTTPS 并填证书 Secret。
     */
    private static final List<Map<String, Object>> GATEWAY_SERVICE_PORTS = List.of(
            gatewayPort("status-port", 15021, "TCP", "", null, null),
            gatewayPort("http2", 80, "TCP", "HTTP", null, null),
            gatewayPort("https", 443, "TCP", "TLS", "Passthrough", null));

    private static Map<String, Object> gatewayPort(String name, int port, String serviceProtocol,
                                                   String listener, String tlsMode, String tlsSecret) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("port", port);
        row.put("targetPort", port);
        row.put("protocol", serviceProtocol);
        row.put("listener", listener);
        if (tlsMode != null) {
            row.put("tlsMode", tlsMode);
        }
        if (tlsSecret != null) {
            row.put("tlsSecret", tlsSecret);
        }
        return row;
    }

    /**
     * 默认按 **ambient** 模式部署：Gateway API CRD → base → istiod → cni（ambient）→ ztunnel → 对外入口 gateway。
     * 六个 release 是一个安装单元，入口名固定 {@code external-gateway}（集群对外拓扑依赖它）。
     *
     * <p>Gateway API 是 Istio 组件的一部分（2026-10-19 合并）：只装 Istio 不装 Gateway API，
     * 网关 / 路由页面不可用 —— 拆成两个组件只会让用户漏装。experimental 通道：
     * TCP/TLS/UDP Route 只在 experimental 里。
     */
    private static final List<ReleaseSpec> ISTIO_RELEASES = List.of(
            new ReleaseSpec("platform-gateway-api", "kube-system", "gateway-api", "1.6.2",
                    Map.of(), Map.of()).withAppVersion("1.6.2"),
            new ReleaseSpec("istio-base", "istio-system", "istio-base", "1.31.3", Map.of(), Map.of())
                    .withAppVersion("1.31.3"),
            // meshID 全局一致：管理平台下的所有集群共用同一个网格 ID（装完再改是破坏性操作）
            // revision 有意不设：平台的升级不做按 revision 的灰度，设了反而要求命名空间打 istio.io/rev 标签
            new ReleaseSpec("istiod", "istio-system", "istio-istiod", "1.31.3",
                    Map.of(
                            "global", Map.of("meshID", "platform-mesh"),
                            // ambient 模式必须由 istiod 显式开启（官方 profile-ambient.yaml 的等价物）。
                            // 不开时 ztunnel 连 15012 会被直接拒绝："ztunnel requires PILOT_ENABLE_AMBIENT=true"
                            // （2026-10-20 实锤）。HBONE metadata 给 waypoint（Envoy）用。
                            // ALPHA_GATEWAY_API：1.30.x 上 TCP/TLS/UDP listener 受它门控（不开时 Gateway 的
                            // TCP listener 判 UnsupportedProtocol，Envoy 不监听该端口 —— 2026-10-26 实锤：milvus
                            // 19530），1.31 起 TCP listener 已转正、该开关不再需要；留着是为了回退 1.30 时仍可用。
                            // ⚠️ 1.30 即使开了也没用：它只监听 v1alpha2 的 TCPRoute，而平台写的是 v1（issue #60744，
                            // 修在 1.31）。这才是升 1.31 的真正原因。
                            "pilot", Map.of("env", Map.of(
                                    "PILOT_ENABLE_AMBIENT", "true",
                                    "PILOT_ENABLE_ALPHA_GATEWAY_API", "true")),
                            // 批次二：网格侧 tracing 的 provider（ingress/waypoint 的 Telemetry 引用它）。
                            // collector 不在时 Envoy 只丢 span，不影响流量
                            "meshConfig", Map.of(
                                    "enableTracing", true,
                                    "defaultConfig", Map.of("proxyMetadata",
                                            Map.of("ISTIO_META_ENABLE_HBONE", "true")),
                                    "extensionProviders", List.of(Map.of(
                                            "name", "platform-otel",
                                            "opentelemetry", Map.of(
                                                    "service", "platform-otel-gateway-collector.monitor"
                                                            + ".svc.cluster.local",
                                                    "port", 4317))))),
                    istiodEditable())
                    .asPrimary().withAppVersion("1.31.3"),
            new ReleaseSpec("istio-cni", "istio-system", "istio-cni", "1.31.3",
                    Map.of("ambient", Map.of("enabled", true)), Map.of()).withAppVersion("1.31.3"),
            // HBONE 是 HTTP/2 多路复用：接收方停读（播放器缓冲够了暂停）的流会钉住连接级窗口。
            // 默认 4MiB 流窗口 / 16MiB 连接窗口 / 每连接 100 流 → 第 4 条暂停的流就把整条连接卡死，
            // 同连接上的其它请求全部挂起（2026-11-12 真集群实测：movie 看视频一会儿全站不可访问）。
            // 调成「每连接流数 × 流窗口 < 连接窗口」：16 × 4MiB = 64MiB < 128MiB，暂停的流再多也挤不死别人。
            // ztunnel 没设内存 limit，窗口只在数据真积压时占内存。
            // 可编辑（2026-11-12 用户要求），取值约束见 HboneWindows
            new ReleaseSpec("ztunnel", "istio-system", "istio-ztunnel", "1.31.3", Map.of(),
                    ztunnelEditable())
                    .withAppVersion("1.31.3"),
            new ReleaseSpec("external-gateway", "istio-system", "istio-gateway", "1.31.3",
                    Map.of("name", "external-gateway"),
                    // 对外入口的 Service：类型 + 端口列表都可在「编辑」表单里改
                    // 应用端口池：池里每个端口预声明在 Service 上（nodePort = port），应用对外暴露从这里分配
                    Map.of("service.type", "LoadBalancer",
                            "service.ports", GATEWAY_SERVICE_PORTS,
                            IngressPortPool.KEY, Map.of("from", 20000, "to", 20999))).withAppVersion("1.31.3"));
}

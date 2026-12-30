package com.coding.platformapi.components;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.MetricsServerPlan;
import com.coding.common.security.NamespaceOwnership;
import com.coding.platformapi.metrics.AllocationMetrics;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 组件的安装方式目录（S3.6）。
 *
 * <p>与 {@link ClusterComponentCatalog} 的分工：那边回答"装没装"（探测判据），
 * 这边回答"怎么装"（chart / 版本 / values 契约）。两者用同一个 component code 关联。
 *
 * <p><b>契约值（🔒）</b>由本目录固定、UI 不可改 —— 写错的后果不是"装不上"，而是"装上了但平台功能用不了"
 * （见 spec §5）。<b>可编辑默认值（⚙️）</b>的 key 是**路径形式**（如
 * {@code prometheus.prometheusSpec.retention}），由 {@code ComponentInstallService} 转成嵌套 Map 后深合并。
 *
 * <p><b>占位符</b>：{@code ${cluster.name}} / {@code ${thanos.receive.url}} / {@code ${calico.podCidr}} /
 * {@code ${calico.encapsulation}} 在安装前由 {@link ValueTemplate} 解析，缺失或为空直接报错。
 * 其中 Thanos Receive 地址可由安装表单填写（{@code thanosRemoteWrite} 标记的 recipe）。
 *
 * <p>⚠️ 同一组件的多个 chart 版本按**新 → 旧**排列：前端升级弹窗直接按这个顺序展示并默认选第一个。
 */
@Component
public class ComponentRecipeCatalog {

    private static final String BUSINESS = "BUSINESS";
    private static final String MANAGEMENT = "MANAGEMENT";

    // ==================== metrics-server（批① 试点） ====================

    private static final List<ReleaseSpec> METRICS_SERVER_RELEASES = List.of(new ReleaseSpec(
            MetricsServerPlan.RELEASE, MetricsServerPlan.NS, MetricsServerPlan.NAME, MetricsServerPlan.VERSION,
            // 🔒 契约值
            //  - args：自签 kubelet 证书的集群不加这个参数，metrics-server 永远 NotReady
            //  - defaultArgs：显式钉住（不依赖 chart 默认值漂移）——优先 InternalIP
            //  - fullnameOverride：官方 chart 默认用 release 名做 fullname（= platform-metrics-server），
            //    而组件探测认的是 deployment `metrics-server` —— 固定名字，探测与安装才对得上
            Map.of("args", List.of("--kubelet-insecure-tls"),
                    "defaultArgs", List.of(
                            "--cert-dir=/tmp",
                            "--kubelet-preferred-address-types=InternalIP",
                            "--kubelet-use-node-status-port",
                            "--metric-resolution=15s"),
                    "fullnameOverride", MetricsServerPlan.NAME),
            // ⚙️ 可编辑默认值
            Map.of("replicas", 1)).asPrimary().withAppVersion("0.9.0"));

    // ==================== prometheus-operator（kube-prometheus-stack） ====================

    /**
     * 平台对它的依赖：监控曲线（Thanos 按 cluster_name 过滤）、SM/PM 页、告警规则、租户 AlertmanagerConfig。
     *
     * <p>几个必须覆盖的默认值：
     * <ul>
     *   <li>四个 {@code *SelectorNilUsesHelmValues=false} + 四个 {@code *NamespaceSelector={}}：
     *       默认值下平台在租户 ns 创建的对象会被 Prometheus <b>静默忽略</b></li>
     *   <li>{@code alertmanagerConfigMatcherStrategy=OnNamespaceExceptForAlertmanagerNamespace}：
     *       Alertmanager 所在 ns（monitor）里的 AMC 处理**全部**告警（平台自己的联动），
     *       租户 ns 的 AMC 仍只处理本 ns 的告警。用 {@code OnNamespace} 平台将收不到任何租户告警</li>
     *   <li>控制面抓取四项关闭：kubeadm 类集群上这些端点只在 127.0.0.1，target 恒 DOWN</li>
     *   <li>{@code crds.upgradeJob.enabled=true}：Helm 不升级 {@code crds/} 目录，
     *       官方 chart 自带的 Job 会在 operator 部署前 apply CRD（CRD 升级的唯一正确姿势）</li>
     * </ul>
     */
    private static List<ReleaseSpec> prometheusReleases(boolean grafanaEnabled, String remoteWriteUrl) {
        Map<String, Object> contract = new LinkedHashMap<>();
        contract.put("prometheus", Map.of("prometheusSpec", Map.of(
                "externalLabels", Map.of("cluster_name", "${cluster.name}"),
                "ruleSelectorNilUsesHelmValues", false,
                "serviceMonitorSelectorNilUsesHelmValues", false,
                "podMonitorSelectorNilUsesHelmValues", false,
                "probeSelectorNilUsesHelmValues", false,
                "ruleNamespaceSelector", Map.of(),
                "serviceMonitorNamespaceSelector", Map.of(),
                "podMonitorNamespaceSelector", Map.of(),
                "probeNamespaceSelector", Map.of(),
                "remoteWrite", List.of(Map.of("url", remoteWriteUrl)))));
        contract.put("kube-state-metrics", Map.of("metricLabelsAllowlist",
                List.of("namespaces=[" + NamespaceOwnership.LABEL + "]")));
        contract.put("additionalPrometheusRulesMap", AllocationMetrics.rules());
        contract.put("alertmanager", Map.of("alertmanagerSpec", Map.of(
                "alertmanagerConfigMatcherStrategy", Map.of("type", "OnNamespaceExceptForAlertmanagerNamespace"),
                "alertmanagerConfigSelector", Map.of(),
                "alertmanagerConfigNamespaceSelector", Map.of())));
        contract.put("kubeApiServer", Map.of("enabled", false));
        contract.put("kubeControllerManager", Map.of("enabled", false));
        contract.put("kubeEtcd", Map.of("enabled", false));
        contract.put("kubeScheduler", Map.of("enabled", false));
        // node_exporter 1.12 的 --collector.cpu.info 是 Bool 且**没有默认值**（默认 false），
        // 不开就没有 node_cpu_info（用户 2026-10-20 要求采集）。
        // ⚠️ extraArgs 是 list，Helm 合并**整体替换**：必须把 chart 默认的两条 filesystem
        //    exclude 原样写回，否则会丢掉「不采 overlay/proc/sys 等文件系统」的默认行为。
        contract.put("prometheus-node-exporter", Map.of("extraArgs", List.of(
                "--collector.filesystem.mount-points-exclude=^/(dev|proc|sys|run/containerd/.+|var/lib/docker/.+|var/lib/kubelet/.+)($|/)",
                "--collector.filesystem.fs-types-exclude=^(autofs|binfmt_misc|bpf|cgroup2?|configfs|debugfs|devpts|devtmpfs|fusectl|hugetlbfs|iso9660|mqueue|nsfs|overlay|proc|procfs|pstore|rpc_pipefs|securityfs|selinuxfs|squashfs|sysfs|tracefs|erofs)$",
                "--collector.cpu.info")));
        contract.put("crds", Map.of("enabled", true, "upgradeJob", Map.of("enabled", true)));

        return List.of(new ReleaseSpec(
                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                contract,
                prometheusEditable(grafanaEnabled)).asPrimary().withAppVersion("v0.94.1"));
    }

    /**
     * ⚙️ management/business 共用的可编辑默认值。**顺序即表单顺序**（LinkedHashMap）。
     *
     * <p>存储拆成「StorageClass + 容量」两个字段，而不是整块 JSON —— SC 从集群下拉选、容量带单位提示。
     * StorageClass 默认空串 = 跟随集群默认存储类；空串**不会**写进 values
     * （K8s 里 {@code storageClassName: ""} 表示"不用动态供给"，会装出 Pending 的 PVC）。
     */
    private static Map<String, Object> prometheusEditable(boolean grafanaEnabled) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("prometheus.prometheusSpec.retention", "15d");
        out.put("prometheus.prometheusSpec.replicas", 1);
        MonitoringStorage.addFields(out, "platform-kps");
        out.put("grafana.enabled", grafanaEnabled);
        return out;
    }

    /**
     * 管理集群内置 Thanos receive 的集群内地址（kps 的 remoteWrite 默认指向它）。
     *
     * <p>端口是 **10908** —— thanos chart 里 receive 的 {@code --remote-write.address=0.0.0.0:10908}
     * 与 Service 的 {@code remote-write} 端口。10902 是它的 HTTP/metrics 端口，19291 是旧版默认值，
     * 两者都不对（2026-10-18 用户指出，已按 chart 渲染结果核对）。
     */
    private static final String THANOS_RECEIVE_IN_CLUSTER =
            "http://platform-thanos-receive.monitor.svc:10908/api/v1/receive";

    /**
     * 管理集群的观测底座：query / receive / storegateway / compactor。
     * 对象存储配置由平台从"凭证 Secret + 表单字段"拼出来后写成
     * {@code platform-thanos-objstore}（见 ThanosObjstoreObjects）。
     */
    private static final List<ReleaseSpec> THANOS_RELEASES = List.of(new ReleaseSpec(
            "platform-thanos", "monitor", "thanos", "0.47.2",
            Map.of(
                    "global", Map.of(
                            "objstore", Map.of(
                                    "createSecret", false,
                                    "secretName", "platform-thanos-objstore",
                                    "secretKey", "objstore.yml"),
                            // chart 默认 global.thanosRules.enabled=true，会下发
                            // thanos-component-absent（compact/query/receive/store 的 absent(up{...})）；
                            // 不开 ServiceMonitor 就没有 up 序列，四条规则会恒 firing（用户实报）。
                            "serviceMonitor", Map.of("enabled", true)),
                    "query", Map.of("replicaCount", 1),
                    "receive", Map.of("replicaCount", 1),
                    "storegateway", Map.of("replicaCount", 1),
                    "bucket", Map.of("enabled", false)),
            thanosEditable()).withAppVersion("v0.42.4"));

    /** compactor 的保留期（对象存储里留多久）；默认值来自 chart，做成表单可改 */
    private static Map<String, Object> thanosEditable() {
        Map<String, Object> editable = new LinkedHashMap<>();
        MonitoringStorage.addFields(editable, "platform-thanos");
        editable.put("compactor.retention.resolutionRaw", "30d");
        editable.put("compactor.retention.resolution5m", "90d");
        editable.put("compactor.retention.resolution1h", "365d");
        return editable;
    }

    // ==================== istio（含 Gateway API CRD） ====================

    /** istiod 可编辑项：副本 / 扩缩容 / 资源 + 网关与 waypoint 的 HBONE 窗口（有序：表单按此排列） */
    private static Map<String, Object> istiodEditable() {
        Map<String, Object> editable = new LinkedHashMap<>();
        editable.put("replicaCount", 1);
        editable.put("autoscaleEnabled", true);
        editable.put("resources", Map.of(
                "requests", Map.of("cpu", "100m", "memory", "256Mi"),
                "limits", Map.of("cpu", "1", "memory", "1Gi")));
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
     * 默认按 **ambient** 模式部署：Gateway API CRD → base → istiod → cni（ambient）→ ztunnel → 对外入口 gateway。
     * 六个 release 是一个安装单元，入口名固定 {@code external-gateway}（集群对外拓扑依赖它）。
     *
     * <p>Gateway API 是 Istio 组件的一部分（2026-10-19 合并）：只装 Istio 不装 Gateway API，
     * 网关 / 路由页面不可用 —— 拆成两个组件只会让用户漏装。experimental 通道：
     * TCP/TLS/UDP Route 只在 experimental 里。
     */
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

    // ==================== tekton ====================

    // 两步安装和健康检查共用 Chart 的资源名。Helm release 另带 platform- 前缀。
    static final String TEKTON_OPERATOR_FULLNAME = "tekton-operator";

    /**
     * Tekton profile 的可选值与默认值（operator 官方语义，v0.81.2 文档）：
     * {@code lite} = 只有 TektonPipeline；{@code basic} = + Trigger / Result / Chain；
     * {@code all} = basic + Dashboard（K8s）。安装表单里可改。
     */
    public static final List<String> TEKTON_PROFILES = List.of("lite", "basic", "all");
    public static final String DEFAULT_TEKTON_PROFILE = "all";

    /**
     * 配额命名空间里 Tekton 的默认资源。Tekton 自己的容器（place-scripts / prepare /
     * working-dir-initializer）和没写资源的 step 容器默认不带 requests/limits，
     * 会被 ResourceQuota 直接拒（"must specify limits.cpu for: place-scripts, prepare, step-clone"）。
     *
     * <p>开关只能落在 Tekton Pipelines 的 config-defaults ConfigMap 上（operator 0.81.2 的
     * TektonConfig 没有独立字段），通过 {@code spec.pipeline.options.configMaps} 注入：
     * <ul>
     *   <li>{@code default:} —— 覆盖所有"没写资源"的 init/普通容器；</li>
     *   <li>四个内部容器再显式列一遍（官方文档推荐，named entry 优先于 default）。</li>
     * </ul>
     * 取值保守（requests 100m/128Mi，limits 500m/512Mi）：要能塞进常见的 requests.cpu=2 配额。
     */
    private static final String TEKTON_DEFAULT_RESOURCES = """
            default:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            prepare:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            place-scripts:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            working-dir-initializer:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            sidecar-tekton-log-results:
              requests:
                cpu: "100m"
                memory: "128Mi"
              limits:
                cpu: "500m"
                memory: "512Mi"
            """;

    /**
     * Tekton 由 operator 安装，契约值落在 TektonConfig 上（通过官方 chart 自带的 {@code extraObjects} 下发）：
     * <ul>
     *   <li>{@code coschedule: pipelineruns} —— **构建缓存的硬前提**：一个 TaskRun 要再挂一块长期
     *       PVC workspace，而 {@code workspaces}（Tekton 默认）下**不允许**一个 TaskRun 挂两个 PVC
     *       类 workspace，会直接被 {@code MarkResourceFailed}（ValidateOnlyOnePVCIsUsed）。
     *       1.15.x 的合法值：workspaces / pipelineruns / isolate-pipelinerun / disabled</li>
     *   <li>{@code options.configMaps['config-defaults']} —— 默认容器资源（见
     *       {@link #TEKTON_DEFAULT_RESOURCES}）；不写它，配额命名空间里 TaskRun 直接被拒。
     *       ⚠️ 不要写 {@code default-container-resource-requirements} 到 spec.pipeline 直属：
     *       0.81.2 的 CRD 没有这个字段，SSA 严格校验会拒。</li>
     *   <li>{@code profile: ${tekton.profile}} —— **安装表单里选**（lite / basic / all，默认 all）；
     *       占位符不能解析为空，否则装出的 Tekton 缺组件而 helm 显示成功</li>
     *   <li>{@code targetNamespace: tekton-pipelines} —— 探测判据就在这个命名空间</li>
     * </ul>
     */
    private static final Map<String, Object> TEKTON_CONFIG = Map.of(
            "apiVersion", "operator.tekton.dev/v1alpha1",
            "kind", "TektonConfig",
            "metadata", Map.of("name", "config"),
            "spec", Map.of(
                    "profile", "${tekton.profile}",
                    "targetNamespace", "tekton-pipelines",
                    // 关掉两个 pruner（`pruner` = 老的 job pruner，`tektonpruner` = 新的事件式）：
                    // 老的那个镜像在 chart 里 tag 字段写的是 **digest**（sha256:…），Harbor 复制规则
                    // 只能按 tag 过滤，digest 永远搬不过来 → CronJob 一直拉不到镜像（2026-11-17 查实：
                    // 仓库 103 个 tag 里没有那个 digest）。保留期本来也由平台自己管
                    // （PipelineArchiveService 归档 + 孤儿 run 对账），让 tekton 删反而会跟归档打架。
                    "pruner", Map.of("disabled", true),
                    "tektonpruner", Map.of("disabled", true),
                    "pipeline", Map.of(
                            "coschedule", "pipelineruns",
                            "options", Map.of(
                                    "configMaps", Map.of(
                                            "config-defaults", Map.of(
                                                    "data", Map.of(
                                                            "default-container-resource-requirements",
                                                            TEKTON_DEFAULT_RESOURCES)))))));

    /**
     * Tekton 是一个组件：官方 **operator chart** + TektonConfig。
     *
     * <p>⚠️ <b>同一个 release 跑两次</b>，不是笔误：
     * <ul>
     *   <li>这个 chart 的 CRD 在 {@code templates/kubernetes-crds.yaml}（由 {@code installCRDs} 控制，
     *       默认 false）—— 不开 {@code installCRDs}，TektonConfig 根本没有 CRD；</li>
     *   <li>而 TektonConfig 是 CR。Helm 在 **Build 阶段**就要把整份 manifest 映射成对象，
     *       那时 CRD 还没进集群，会报
     *       "no matches for kind TektonConfig ... ensure CRDs are installed first"。</li>
     * </ul>
     * 所以第一遍只装 CRD + operator（不含 extraObjects），第二遍再下发 TektonConfig ——
     * 第二遍启动新的 helm 进程，discovery 里已经有这些 CRD。
     * k8s-server 的多 release 执行是**顺序**的、失败即停，正好保证这个次序。
     */
    private static final Map<String, Object> TEKTON_CRD_VALUES = Map.of(
            "installCRDs", true,
            // operator 自己注册的 webhook 配置**硬编码** service `tekton-operator-webhook`
            // （官方默认 release 名）；我们的 release 带 platform- 前缀，不覆盖的话资源名对不上，
            // TektonConfig 会被 webhook 拒（service not found）。2026-10-18 实装踩到。
            "fullnameOverride", TEKTON_OPERATOR_FULLNAME,
            // TektonConfig 由平台下发：关掉 operator 的自动安装，否则两边抢同一个 config
            "operator", Map.of("autoInstallComponents", false));

    private static final Map<String, Object> TEKTON_FULL_VALUES = Map.of(
            "installCRDs", true,
            "fullnameOverride", TEKTON_OPERATOR_FULLNAME,
            "operator", Map.of("autoInstallComponents", false),
            "extraObjects", List.of(TEKTON_CONFIG));

    private static final List<ReleaseSpec> TEKTON_RELEASES = List.of(
            new ReleaseSpec("platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                    TEKTON_CRD_VALUES, Map.of()).asPrimary().withAppVersion("v0.81.2"),
            new ReleaseSpec("platform-tekton-operator", "tekton-operator", "tekton-operator", "0.81.2",
                    TEKTON_FULL_VALUES, Map.of()).withAppVersion("v0.81.2"));

    // ==================== calico ====================

    /**
     * Calico 作为一个整体安装（operator + Installation CR）—— 同一个 release。
     *
     * <p>⚠️ 最高风险组件：CIDR / encapsulation 与集群现有网络不一致会**直接断网**。
     * 两个值来自平台配置（{@code platform.calico.*}），为空时安装前报错。
     *
     * <p>只保留平台用得到的东西：Calico API Server / Goldmane（流量日志）/ Whisker（可视化 UI）
     * 都不是平台功能所需，默认关闭（chart 默认三者都是开）。
     *
     * <p>{@code tigera-operator} 组件因此**没有独立 recipe**：operator 单独安装没有产品意义，
     * 而两个 recipe 共用同一 release 会让"升级 operator"把 Installation CR 删掉（断网）。
     */
    private static final List<ReleaseSpec> CALICO_RELEASES = List.of(
            // CRD 单独一个 chart —— tigera-operator chart **不含 CRD**（官方 docs 用
            // `helm template ... | kubectl apply --server-side` 先装）。不先装它，下面 release 里的
            // Installation 在 manifest Build 阶段就报
            // "no matches for kind Installation in version operator.tigera.io/v1 ... ensure CRDs are installed first"
            // （2026-10-22 实锤）。Hooks/App 内的 MutatingAdmissionPolicy 由 chart 按
            // .Capabilities.APIVersions 选版本，helm install 时取自真实集群。
            // ⚠️ 这些 CRD 是模板资源而非 chart 的 crds/ 目录 → 算该 release 的托管对象，
            //    人工 `helm uninstall` 会连 CRD 一起删（随之删除全部 Calico 对象）。平台不提供卸载。
            // ⚠️ 这个 chart 渲染后 3.5MB，而 Helm 会把**整个 chart** 存进 release Secret（1MiB 上限）——
            //    当 Helm release 装会报 `Secret sh.helm.release.v1.platform-calico-crds.v1 ... Too long`
            //    （2026-10-22 实测）。所以走 server-side apply（官方 docs 也是 helm template | kubectl apply），
            //    不建 Helm release；下面的 operator release 仍是普通 Helm release。
            new ReleaseSpec("platform-calico-crds", "tigera-operator", "projectcalico-crds", "v3.33.0",
                    Map.of(), Map.of()).withAppVersion("v3.33.0")
                    .withApplyMode(ReleaseSpec.APPLY_SERVER_SIDE),
            new ReleaseSpec("platform-tigera-operator", "tigera-operator", "tigera-operator", "v3.33.0",
                    Map.of(
                            "installation", Map.of(
                                    "enabled", true,
                                    "calicoNetwork", Map.of(
                                            "ipPools", List.of(Map.of(
                                                    "cidr", "${calico.podCidr}",
                                                    "encapsulation", "${calico.encapsulation}")))),
                            "apiServer", Map.of("enabled", false),
                            "goldmane", Map.of("enabled", false),
                            "whisker", Map.of("enabled", false)),
                    Map.of()).asPrimary().withAppVersion("v3.33.0"));

    // ==================== cert-manager / otel-operator ====================

    private static final List<ReleaseSpec> CERT_MANAGER_RELEASES = List.of(new ReleaseSpec(
            "platform-cert-manager", "cert-manager", "cert-manager", "v1.21.2",
            // 🔒 CRD 必须跟着 chart 走且卸载保留：否则升级/卸载会删掉全部证书对象
            Map.of("crds", Map.of("enabled", true, "keep", true)), Map.of())
            .asPrimary().withAppVersion("v1.21.2"));

    /**
     * OTel operator 两遍共用：第一遍装 CRD + operator，第二遍用 {@code extraObjects} 下发
     * Instrumentation / collector（CRD 是 templates，同一份 manifest 里会报
     * {@code no matches for kind ... ensure CRDs are installed first}，与 Tekton 同一个坑）。
     *
     * <p>collector 镜像固定 contrib：operator 默认的 {@code -k8s} 发行版不含 elasticsearch exporter。
     */
    private static final Map<String, Object> OTEL_OPERATOR_VALUES = Map.of(
            // 两个阶段都要把保留策略写入 Helm 的修订清单，避免卸载时删除 CRD 及所有命名空间的实例。
            "crds", Map.of("annotations", Map.of("helm.sh/resource-policy", "keep")),
            // 🔒 webhook 证书由 cert-manager 签发
            "admissionWebhooks", Map.of("certManager", Map.of("enabled", true)),
            "manager", Map.of("collectorImage", Map.of(
                    "repository", "ghcr.io/open-telemetry/opentelemetry-collector-releases/"
                            + "opentelemetry-collector-contrib",
                    "tag", "0.161.0")));

    private static final ReleaseSpec OTEL_OPERATOR_PASS1 = new ReleaseSpec(
            "platform-otel-operator", "opentelemetry-operator-system", "otel-operator", "0.126.0",
            OTEL_OPERATOR_VALUES, Map.of()).asPrimary().withAppVersion("0.161.0");

    private static final ReleaseSpec OTEL_OPERATOR_PASS2 = new ReleaseSpec(
            "platform-otel-operator", "opentelemetry-operator-system", "otel-operator", "0.126.0",
            OTEL_OPERATOR_VALUES, Map.of()).withAppVersion("0.161.0");

    /**
     * Tempo（traces 后端，仅管理集群）。
     *
     * <p>{@code preserveUnknownPlaceholders=true}：{@code ${MINIO_ACCESS_KEY}} /
     * {@code ${MINIO_SECRET_KEY}} 必须留到 Tempo 启动时由 {@code -config.expand-env=true} 展开，
     * 平台的 ValueTemplate 不能把它们当未知占位符拒掉。
     * bucket / endpoint 是平台占位符（表单值），由 ValueTemplate 解析。
     * ⚠️ 不写 {@code prefix}：Tempo 用独立桶（默认 {@code tempo}），block 直接落在桶根，
     *    不与 Thanos 的 {@code thanos} 桶/前缀混用。
     */
    /** Tempo 的可编辑默认值：资源 + 持久化（持久化只在首次安装时可选，见 README §3） */
    private static Map<String, Object> tempoEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tempo.resources", Map.of(
                "requests", Map.of("cpu", "200m", "memory", "512Mi"),
                "limits", Map.of("cpu", "1", "memory", "2Gi")));
        // ⚠️ 这两个是 StatefulSet 的 volumeClaimTemplates：K8s 不允许改既有 STS 的模板，
        //    所以只对新装生效；ComponentInstallService 对「已装实例上改动」会直接拒绝
        out.put("persistence.storageClassName", "nfs-client");
        out.put("persistence.size", "20Gi");
        return out;
    }

    private static final ReleaseSpec TEMPO_RELEASE = new ReleaseSpec(
            "platform-tempo", "monitor", "tempo", "3.2.0",
            Map.of(
                    "tempo", Map.of(
                            "storage", Map.of("trace", Map.of(
                                    "backend", "s3",
                                    "s3", Map.of(
                                            "bucket", "${tempo.minio.bucket}",
                                            "endpoint", "${tempo.minio.endpoint}",
                                            "access_key", "${MINIO_ACCESS_KEY}",
                                            "secret_key", "${MINIO_SECRET_KEY}"),
                                    "wal", Map.of("path", "/var/tempo/wal"))),
                            "extraArgs", Map.of("config.expand-env", "true"),
                            "extraEnvFrom", List.of(Map.of("secretRef",
                                    Map.of("name", "platform-tempo-objstore"))),
                            // 内网部署：不发 usage report；保留期由安装表单覆盖（默认 168h）
                            "reportingEnabled", false,
                            "retention", "168h"),
                    // 持久化的 storageClassName / size 在 editableValues（表单可改），这里只钉「要持久化」
                    "persistence", Map.of("enabled", true)),
            // 资源限制与持久化走 editableValues：契约值最后压，放这里用户才改得动
            tempoEditable(),
            true).withAppVersion("3.1.0");

    // ==================== 对象存储（SeaweedFS） ====================

    /**
     * SeaweedFS：集群级一套对象存储服务（master / volume / filer / s3 网关），
     * **不是**每租户一个实例 —— 桶与 AK/SK 后续由平台分配，应用只拿 endpoint + 桶名 + 凭据。
     *
     * <p>⚠️ **版本 4.48.0 是有意的**：chart 的镜像 tag 直接取 {@code Chart.yaml} 的 appVersion，
     * 而 Docker Hub 上 {@code chrislusf/seaweedfs:4.49} 至今没有发布（只有 {@code 4.49_large_disk_foundationdb}），
     * 装 4.49.0 会 {@code manifest unknown}（2026-10-24 用户实装报错）。升级 chart 前先确认
     * appVersion 对应的镜像 tag 在 registry 上存在。
     *
     * <p>名字钉 {@code fullnameOverride: seaweedfs}：组件探测认工作负载 {@code seaweedfs-master}，
     * release 名（{@code platform-seaweedfs}）变了也不影响探测。
     *
     * <p>{@code createClusterRole=false}：chart 默认给 S3 网关的 ServiceAccount 一个**集群级**
     * 「任意 Pod 读写」角色（Cloud Drive 场景用）。平台只把它当 S3 用，不给存储组件这种权限。
     *
     * <p>{@code enableSecurity=false}：组件间 mTLS / JWT 暂不开（内网、平台自用）；
     * <b>S3 凭据校验另由 {@code s3.enableAuth=true} 控制，必须开</b> —— 不开就是匿名可写。
     *
     * <p>StorageClass / 容量 / 副本数不在这里：它们落在 {@code volume.dataDirs}（list）与
     * {@code *.data}（map）里，由安装表单参数拼出（见 {@code SeaweedInstallRequest}）。
     */
    private static Map<String, Object> seaweedResources(String cpuRequest, String memRequest,
                                                        String cpuLimit, String memLimit) {
        return Map.of("requests", Map.of("cpu", cpuRequest, "memory", memRequest),
                "limits", Map.of("cpu", cpuLimit, "memory", memLimit));
    }

    /**
     * S3 网关的**集群内**地址：由主 release 的 {@code fullnameOverride} + 命名空间决定
     * （chart 的 S3 端口默认 8333）。
     *
     * <p>用途：集群没配 {@code k8s_cluster.object_storage_url} 时的推导值，以及安装表单
     * 「S3 对外地址」的默认值。⚠️ 只有当平台**够得着**该集群的 ClusterIP 时这个推导才成立；
     * 平台在集群外/业务集群时要在集群配置里填暴露后的地址。
     */
    public static String seaweedS3InClusterEndpoint() {
        ReleaseSpec seaweed = SEAWEEDFS_RELEASES.stream().filter(ReleaseSpec::primary).findFirst()
                .orElse(SEAWEEDFS_RELEASES.get(0));
        Object fullname = seaweed.contractValues().get("fullnameOverride");
        String name = fullname instanceof String s && !s.isBlank() ? s : "seaweedfs";
        return "http://" + name + "-s3." + seaweed.namespace() + ":8333";
    }

    /** SeaweedFS 四个工作负载的资源限制默认值（表单的「资源限制」组，可改） */
    private static Map<String, Object> seaweedEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        // s3 网关：常驻 ~50Mi，但并发 GET 的读缓冲会瞬时吃几百 MiB（-readerCacheSizeMB=256MiB 是上限）；
        // 512Mi 实测被 OOMKilled，给 1Gi
        out.put("s3.resources", seaweedResources("50m", "128Mi", "500m", "1Gi"));
        // filer：leveldb 缓存常驻 ~450Mi，512Mi 贴着上限
        out.put("filer.resources", seaweedResources("50m", "128Mi", "500m", "1Gi"));
        // volume：11 天的 chunk 常驻 ~900Mi
        out.put("volume.resources", seaweedResources("100m", "256Mi", "1", "2Gi"));
        // master 的请求量和上限单独配置，不沿用数据卷进程的资源额度。
        out.put("master.resources", seaweedResources("50m", "128Mi", "500m", "512Mi"));
        return out;
    }

    private static final List<ReleaseSpec> SEAWEEDFS_RELEASES = List.of(new ReleaseSpec(
            "platform-seaweedfs", "platform-storage", "seaweedfs", "4.48.0",
            Map.of(
                    "fullnameOverride", "seaweedfs",
                    "global", Map.of("seaweedfs", Map.of(
                            "createClusterRole", false,
                            // 组件间加密暂不开；S3 的 AK/SK 校验在 s3.enableAuth
                            "enableSecurity", false)),
                    // S3 网关是这个组件的意义所在；admin 管理台由安装表单决定（默认不装，见 applySeaweedValues）
                    // identities 配置由平台接管（SeaweedS3Service 在 helm 之前创建 platform-seaweedfs-s3-config）：
                    // 只有这样平台才能按桶发 AK/SK（bucket-scoped actions）
                    //
                    // ⚠️ readerCacheSizeMB 必须显式给：weed s3 的默认值是 0 = **不限**读缓冲，
                    //    Tempo/Milvus 并发 GET 时网关内存会一路涨到 OOM（2026-10-30 实测：
                    //    OOMKilled 连发 20+ 次，S3 不可用 → Tempo 查询 500 "no healthy upstream"）。
                    //    256MiB 是上游 ReaderCacheBudget 自己的默认预算，够用且把上界钉死。
                    //    **不进表单**：0 的语义是「不限」，交给用户等于把这次的炸点交出去。
                    "s3", Map.of("enabled", true, "enableAuth", true,
                            "existingConfigSecret", "platform-seaweedfs-s3-config",
                            "extraArgs", List.of("-readerCacheSizeMB=256"))),
            // ⚠️ 资源限制必须在 editableValues（而不是 contractValues）：mergeValues 里
            //    契约值最后压、用户值压不动它，放错地方的表单改了也不生效
            seaweedEditable()).asPrimary().withAppVersion("4.48"));


    // ==================== Harbor（镜像仓库） ====================

    /**
     * Harbor 作为可安装组件。
     *
     * <p>暴露走 Gateway API HTTPRoute（{@code expose.type=route}）：chart 在 route 模式下**不部署 nginx**，
     * 直接把 core / portal 的 ClusterIP Service 挂到 {@code istio-system/external-gateway}。
     * 前置组件 istio 是硬要求 —— 没有 Gateway，装了也访问不到。
     *
     * <p>管理口令与 secretKey 由平台生成进 Secret {@code platform-harbor-secrets}，
     * values 里只引用名字，因此不会进操作记录的 values 快照。
     */
    private static final List<ReleaseSpec> HARBOR_RELEASES = List.of(new ReleaseSpec(
            "platform-harbor", "harbor", "harbor", "1.19.4",
            harborContract(), harborEditable()).asPrimary().withAppVersion("2.15.4"));

    private static Map<String, Object> harborContract() {
        Map<String, Object> contract = new LinkedHashMap<>();
        contract.put("fullnameOverride", "harbor");
        // 暴露方式（route / loadBalancer / nodePort）与 externalURL 由安装表单拼接（applyHarborValues）
        contract.put("existingSecretAdminPassword", "platform-harbor-secrets");
        contract.put("existingSecretSecretKey", "platform-harbor-secrets");
        contract.put("persistence", Map.of("enabled", true, "resourcePolicy", "keep"));
        // Harbor 内置数据库的资源配置位于 internal 下，和外部数据库参数分开。
        contract.put("database", Map.of("type", "internal",
                "internal", Map.of("resources", harborResources("100m", "256Mi", "1", "1Gi"))));
        // Redis 同样选择内置实例，按其独立的资源请求量和上限配置。
        contract.put("redis", Map.of("type", "internal",
                "internal", Map.of("resources", harborResources("50m", "128Mi", "500m", "256Mi"))));
        // 其余子组件的资源直接写入各自的 resources，参数依次为 CPU、内存的请求量和上限。
        contract.put("core", Map.of("resources", harborResources("100m", "256Mi", "1", "1Gi")));
        contract.put("portal", Map.of("resources", harborResources("50m", "128Mi", "500m", "256Mi")));
        contract.put("registry", Map.of("resources", harborResources("100m", "256Mi", "1", "1Gi")));
        contract.put("jobservice", Map.of("resources", harborResources("100m", "256Mi", "1", "1Gi")));
        contract.put("trivy", Map.of("resources", harborResources("100m", "256Mi", "1", "1Gi")));
        return contract;
    }

    private static Map<String, Object> harborResources(String cpuRequest, String memRequest,
                                                       String cpuLimit, String memLimit) {
        return Map.of("requests", Map.of("cpu", cpuRequest, "memory", memRequest),
                "limits", Map.of("cpu", cpuLimit, "memory", memLimit));
    }

    /** Harbor 的 PVC 字段是 chart 原生命名（`*.storageClass` / `*.size`），不是 Prometheus 那套 */
    private static Map<String, Object> harborEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("persistence.persistentVolumeClaim.registry.storageClass", "");
        out.put("persistence.persistentVolumeClaim.registry.size", "20Gi");
        out.put("persistence.persistentVolumeClaim.jobservice.jobLog.storageClass", "");
        out.put("persistence.persistentVolumeClaim.jobservice.jobLog.size", "1Gi");
        out.put("persistence.persistentVolumeClaim.database.storageClass", "");
        out.put("persistence.persistentVolumeClaim.database.size", "5Gi");
        out.put("persistence.persistentVolumeClaim.redis.storageClass", "");
        out.put("persistence.persistentVolumeClaim.redis.size", "1Gi");
        out.put("persistence.persistentVolumeClaim.trivy.storageClass", "");
        out.put("persistence.persistentVolumeClaim.trivy.size", "5Gi");
        out.put("trivy.enabled", false);
        return out;
    }

    // ==================== NFS CSI 驱动（卷快照） ====================

    /** 新建的存储类名：避开集群上已有的 nfs-subdir 存储类（如 nfs-client），两者并存、互不影响 */
    public static final String CSI_NFS_STORAGE_CLASS = "nfs-csi";

    public static final String CSI_NFS_SERVER_KEY = "storageClass.parameters.server";
    public static final String CSI_NFS_SHARE_KEY = "storageClass.parameters.share";
    public static final String CSI_NFS_RECLAIM_KEY = "storageClass.reclaimPolicy";

    /**
     * NFS 地址 / 导出目录必须由表单给（默认空串，{@code ComponentInstallService} 校验必填）。
     * 回收策略默认 Retain：这个存储类要用来承接迁移数据，误删 PVC 不该连带删数据。
     */
    private static Map<String, Object> csiNfsEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(CSI_NFS_SERVER_KEY, "");
        out.put(CSI_NFS_SHARE_KEY, "");
        out.put(CSI_NFS_RECLAIM_KEY, "Retain");
        out.put("volumeSnapshotClass.deletionPolicy", "Delete");
        return out;
    }

    /**
     * 两遍共用的契约值。{@code volumeSnapshotClass.create} <b>有意不写在这里</b>：
     * 第一遍新装时取 chart 默认 false；重装/编辑时从快照继承 true，
     * 这样升级不会先删掉快照类再建回来（写死 false 就会）。
     *
     * <p>不设默认存储类：是否切默认由管理员迁移完数据后自己决定。
     * 不设 mountOptions：让客户端和 NFS 服务端自己协商协议版本。
     */
    private static Map<String, Object> csiNfsContract() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("externalSnapshotter", Map.of("enabled", true,
                "customResourceDefinitions", Map.of("enabled", true)));
        out.put("controller", Map.of("enableSnapshotter", true));
        out.put("storageClass", Map.of("create", true, "name", CSI_NFS_STORAGE_CLASS,
                "volumeBindingMode", "Immediate"));
        out.put("volumeSnapshotClass", Map.of("name", "nfs-csi-snapclass"));
        return out;
    }

    /**
     * 第一遍：驱动 + 快照控制器 + CRD + 存储类。
     * 第二遍才建 VolumeSnapshotClass：CRD 在 templates 里，同一份 manifest 里带 CR 会报
     * {@code no matches for kind}（与 Tekton / OTel 同一个坑）。
     */
    private static final List<ReleaseSpec> CSI_NFS_RELEASES = List.of(
            new ReleaseSpec("platform-csi-driver-nfs", "kube-system", "csi-driver-nfs", "4.13.6",
                    csiNfsContract(), csiNfsEditable()).asPrimary().withAppVersion("4.13.6"),
            new ReleaseSpec("platform-csi-driver-nfs", "kube-system", "csi-driver-nfs", "4.13.6",
                    DeepMerge.merge(csiNfsContract(),
                            Map.of("volumeSnapshotClass", Map.of("create", true))),
                    csiNfsEditable()).withAppVersion("4.13.6"));

    // ==================== 汇总 ====================

    private static final List<ReleaseSpec> GPU_RELEASES = List.of(new ReleaseSpec(
            "platform-gpu-operator", "gpu-operator", "gpu-operator", "v26.7.3",
            Map.of("clusterPolicy", Map.of("deployCR", false), "gpuCluster", Map.of("deployCR", true),
                    "draDriver", Map.of("computeDomains", Map.of("enabled", false)),
                    "driver", Map.of("nvidiaDriverCRD", Map.of("enabled", true, "deployDefaultCR", true)),
                    "operator", Map.of("upgradeCRD", true)),
            Map.of("driver.enabled", true, "nfd.enabled", true))
            .withAppVersion("v26.7.3").asPrimary());

    private static final Map<String, Map<String, ComponentRecipe>> RECIPES = Map.ofEntries(
            Map.entry("longhorn", profiles(List.of(new ReleaseSpec(LonghornPlan.RELEASE, LonghornPlan.NS,
                    "longhorn", LonghornPlan.VERSION, Map.of(), Map.of())
                    .withAppVersion("v" + LonghornPlan.VERSION).asPrimary()),
                    Set.of(ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.UNINSTALL))),
            Map.entry(MetricsServerPlan.NAME, profiles(METRICS_SERVER_RELEASES, Set.of(
                    ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.EDIT, ComponentAction.UNINSTALL))),
            Map.entry("prometheus-operator", Map.of(
                    // 业务集群：上报到表单里填的 Thanos Receive
                    BUSINESS, new ComponentRecipe(BUSINESS, prometheusReleases(false, "${thanos.receive.url}"),
                            List.of(), true, true, false).withUninstall(),
                    // 管理集群：自带 Thanos 底座，remoteWrite 默认指向集群内 receive；
                    // 表单仍然暴露（跨集群/外部地址场景要能改），预填这个集群内地址
                    MANAGEMENT, new ComponentRecipe(MANAGEMENT, withThanos(
                            prometheusReleases(true, THANOS_RECEIVE_IN_CLUSTER)), List.of(), true, true, true, false,
                            THANOS_RECEIVE_IN_CLUSTER))),
            Map.entry("istio", profiles(ISTIO_RELEASES, ComponentRecipe.STANDARD_ACTIONS)),
            // Tekton 是一个组件：operator chart + TektonConfig 同一个 release（与 calico 同形），
            // 不再单列 tekton-operator
            Map.entry("tekton", Map.of(
                    BUSINESS, new ComponentRecipe(BUSINESS, TEKTON_RELEASES, List.of(),
                            false, false, false, false, null, true).withUninstall(),
                    MANAGEMENT, new ComponentRecipe(MANAGEMENT, TEKTON_RELEASES, List.of(),
                            false, false, false, false, null, true).withUninstall())),
            Map.entry("calico", Map.of(
                    BUSINESS, new ComponentRecipe(BUSINESS, CALICO_RELEASES, List.of(), false, false, false, true),
                    MANAGEMENT, new ComponentRecipe(MANAGEMENT, CALICO_RELEASES, List.of(), false, false, false, true))),
            Map.entry("cert-manager", profiles(CERT_MANAGER_RELEASES, ComponentRecipe.UNINSTALL_ACTIONS)),
            Map.entry("gpu-operator", profiles(GPU_RELEASES,
                    Set.of(ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.REUSE))),
            Map.entry("csi-driver-nfs", profiles(CSI_NFS_RELEASES, ComponentRecipe.UNINSTALL_ACTIONS)),
            // 对象存储：安装表单带 StorageClass/容量/副本数（seaweedStorage=true）
            Map.entry("seaweedfs", Map.of(
                    BUSINESS, new ComponentRecipe(BUSINESS, SEAWEEDFS_RELEASES, List.of(),
                            false, false, false, false, null, false, null, true),
                    MANAGEMENT, new ComponentRecipe(MANAGEMENT, SEAWEEDFS_RELEASES, List.of(),
                            false, false, false, false, null, false, null, true))),
            // 镜像仓库**只在管理集群装**（业务集群没有它，镜像来源自动回退到管理集群那一个），
            // 所以这里只有 MANAGEMENT 一份 —— 业务集群的组件列表里不会出现它（用户 2026-10-29 定）
            Map.entry("harbor", Map.of(
                    MANAGEMENT, new ComponentRecipe(MANAGEMENT, HARBOR_RELEASES, List.of(),
                            false, false, false, false, null, false, null, false, true))),
            // OTel 采集栈：operator 两遍 + Tempo（管理集群）。Tempo 夹在两遍 operator 之间，
            // 第一遍先落 CRD，Tempo 作为后端就绪后再下发 Instrumentation/collector。
            Map.entry("otel-operator", Map.of(
                    BUSINESS, new ComponentRecipe(BUSINESS,
                            List.of(OTEL_OPERATOR_PASS1, OTEL_OPERATOR_PASS2), List.of("cert-manager"),
                            false, false, false, false, null, false,
                            new OtelRecipe(true, false, true, "")).withUninstall(),
                    MANAGEMENT, new ComponentRecipe(MANAGEMENT,
                            List.of(OTEL_OPERATOR_PASS1, TEMPO_RELEASE, OTEL_OPERATOR_PASS2),
                            List.of("cert-manager"),
                            false, false, false, false, null, false,
                            new OtelRecipe(true, true, true, "platform-tempo.monitor.svc:4317")))));

    /** 无前置依赖且两个画像的发布与操作范围一致时，共用这份声明。 */
    private static Map<String, ComponentRecipe> profiles(List<ReleaseSpec> releases, Set<ComponentAction> actions) {
        return Map.of(
                BUSINESS, new ComponentRecipe(BUSINESS, releases, List.of(), actions),
                MANAGEMENT, new ComponentRecipe(MANAGEMENT, releases, List.of(), actions));
    }

    /** 管理集群的 Prometheus recipe 末尾追加 Thanos 底座 */
    private static List<ReleaseSpec> withThanos(List<ReleaseSpec> prometheus) {
        List<ReleaseSpec> out = new ArrayList<>(prometheus);
        out.addAll(THANOS_RELEASES);
        return List.copyOf(out);
    }

    /** 可编辑字段的展示文案（key 是路径形式）；没有登记的 key 原样显示 */
    private static final Map<String, String> EDITABLE_LABELS = Map.ofEntries(
            Map.entry("driver.enabled", "由 Operator 部署驱动"),
            Map.entry("nfd.enabled", "安装节点特征发现（NFD）"),
            Map.entry("prometheus.prometheusSpec.retention", "指标保留时长（如 15d）"),
            Map.entry("prometheus.prometheusSpec.replicas", "Prometheus 副本数"),
            Map.entry("grafana.enabled", "部署 Grafana"),
            Map.entry("replicaCount", "副本数"),
            Map.entry("autoscaleEnabled", "自动扩缩容"),
            Map.entry("resources", "资源限制"),
            Map.entry("service.type", "Service 类型"),
            Map.entry("service.ports", "端口列表"),
            Map.entry(IngressPortPool.KEY, "应用端口池"),
            Map.entry("compactor.retention.resolutionRaw", "原始数据保留期"),
            Map.entry("compactor.retention.resolution5m", "5m 降采样保留期"),
            Map.entry("compactor.retention.resolution1h", "1h 降采样保留期"),
            Map.entry("persistence.persistentVolumeClaim.registry.storageClass", "镜像存储类"),
            Map.entry("persistence.persistentVolumeClaim.registry.size", "镜像存储容量"),
            Map.entry("persistence.persistentVolumeClaim.jobservice.jobLog.storageClass", "作业日志存储类"),
            Map.entry("persistence.persistentVolumeClaim.jobservice.jobLog.size", "作业日志容量"),
            Map.entry("persistence.persistentVolumeClaim.database.storageClass", "数据库存储类"),
            Map.entry("persistence.persistentVolumeClaim.database.size", "数据库容量"),
            Map.entry("persistence.persistentVolumeClaim.redis.storageClass", "Redis 存储类"),
            Map.entry("persistence.persistentVolumeClaim.redis.size", "Redis 容量"),
            Map.entry("persistence.persistentVolumeClaim.trivy.storageClass", "扫描器存储类"),
            Map.entry("persistence.persistentVolumeClaim.trivy.size", "扫描器容量"),
            Map.entry("trivy.enabled", "安装 Trivy 镜像扫描"),
            Map.entry("replicas", "副本数"),
            Map.entry(CSI_NFS_SERVER_KEY, "NFS 服务地址（必填，安装后不可改）"),
            Map.entry(CSI_NFS_SHARE_KEY, "NFS 导出目录（必填，安装后不可改）"),
            Map.entry(CSI_NFS_RECLAIM_KEY, "PVC 删除后的数据（安装后不可改）"),
            Map.entry("volumeSnapshotClass.deletionPolicy", "快照删除后的数据"),
            // SeaweedFS 四个工作负载 / Tempo：表单里一行一个，label 只写组件名
            Map.entry("s3.resources", "S3 网关"),
            Map.entry("filer.resources", "Filer"),
            Map.entry("volume.resources", "Volume"),
            Map.entry("master.resources", "Master"),
            Map.entry("tempo.resources", "Tempo"),
            // Tempo 的持久化（StatefulSet volumeClaimTemplates；只在首次安装时可选）
            Map.entry("persistence.storageClassName", "存储类"),
            Map.entry("persistence.size", "容量"),
            Map.entry(HboneWindows.ISTIOD_STREAM_KEY, "单个请求的缓冲上限"),
            Map.entry(HboneWindows.ISTIOD_CONNECTION_KEY, "整条连接的缓冲上限"),
            Map.entry(HboneWindows.ZTUNNEL_STREAMS_KEY, "每条连接最多同时承载的请求数"),
            Map.entry(HboneWindows.ZTUNNEL_STREAM_KEY, "单个请求的缓冲上限"),
            Map.entry(HboneWindows.ZTUNNEL_CONNECTION_KEY, "整条连接的缓冲上限"));

    /**
     * 可编辑字段的分组（前端按组渲染小节标题，顺序 = 字段首次出现顺序）。
     * 没有列在这里的 key 落到「其他配置」。
     */
    private static final Map<String, String> EDITABLE_GROUPS = Map.ofEntries(
            Map.entry("replicas", "基础配置"),
            Map.entry("grafana.enabled", "基础配置"),
            Map.entry("prometheus.prometheusSpec.replicas", "基础配置"),
            Map.entry("prometheus.prometheusSpec.retention", "指标保留"),
            Map.entry("replicaCount", "控制面（istiod）"),
            Map.entry("autoscaleEnabled", "控制面（istiod）"),
            Map.entry("resources", "控制面（istiod）"),
            Map.entry("service.type", "对外入口（external-gateway）"),
            Map.entry("service.ports", "对外入口（external-gateway）"),
            Map.entry(IngressPortPool.KEY, "对外入口（external-gateway）"),
            Map.entry("compactor.retention.resolutionRaw", "Thanos 对象存储（管理集群）"),
            Map.entry("compactor.retention.resolution5m", "Thanos 对象存储（管理集群）"),
            Map.entry("compactor.retention.resolution1h", "Thanos 对象存储（管理集群）"),
            Map.entry("persistence.persistentVolumeClaim.registry.storageClass", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.registry.size", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.jobservice.jobLog.storageClass", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.jobservice.jobLog.size", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.database.storageClass", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.database.size", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.redis.storageClass", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.redis.size", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.trivy.storageClass", "存储（Harbor）"),
            Map.entry("persistence.persistentVolumeClaim.trivy.size", "存储（Harbor）"),
            Map.entry("trivy.enabled", "镜像扫描"),
            Map.entry(CSI_NFS_SERVER_KEY, "存储类 nfs-csi"),
            Map.entry(CSI_NFS_SHARE_KEY, "存储类 nfs-csi"),
            Map.entry(CSI_NFS_RECLAIM_KEY, "存储类 nfs-csi"),
            Map.entry("volumeSnapshotClass.deletionPolicy", "卷快照"),
            // SeaweedFS / Tempo 的资源：一个组件一组，四行（各工作负载）共用小节
            Map.entry("s3.resources", "资源限制"),
            Map.entry("filer.resources", "资源限制"),
            Map.entry("volume.resources", "资源限制"),
            Map.entry("master.resources", "资源限制"),
            Map.entry("tempo.resources", "资源限制"),
            Map.entry("persistence.storageClassName", "Tempo 存储（持久化）"),
            Map.entry("persistence.size", "Tempo 存储（持久化）"),
            Map.entry(HboneWindows.ISTIOD_STREAM_KEY, HboneWindows.ENVOY_GROUP),
            Map.entry(HboneWindows.ISTIOD_CONNECTION_KEY, HboneWindows.ENVOY_GROUP),
            Map.entry(HboneWindows.ZTUNNEL_STREAMS_KEY, HboneWindows.ZTUNNEL_GROUP),
            Map.entry(HboneWindows.ZTUNNEL_STREAM_KEY, HboneWindows.ZTUNNEL_GROUP),
            Map.entry(HboneWindows.ZTUNNEL_CONNECTION_KEY, HboneWindows.ZTUNNEL_GROUP));

    /** 查找组件所属的分组。 */
    public static String groupOf(String key) {
        MonitoringStorage volume = MonitoringStorage.forField(key);
        if (volume != null) {
            return volume.name();
        }
        return EDITABLE_GROUPS.getOrDefault(key, "其他配置");
    }

    /**
     * 枚举型可编辑字段的候选值（前端渲染成下拉）。没有列在这里的按默认值的 Java 类型推断控件。
     */
    private static final Map<String, List<String>> EDITABLE_OPTIONS = Map.of(
            "service.type", List.of("LoadBalancer", "NodePort", "ClusterIP"),
            CSI_NFS_RECLAIM_KEY, List.of("Retain", "Delete"),
            "volumeSnapshotClass.deletionPolicy", List.of("Delete", "Retain"));

    /** 读取组件展示名称。 */
    public static String labelOf(String key) {
        MonitoringStorage volume = MonitoringStorage.forField(key);
        if (volume != null) {
            return volume.label(key);
        }
        return EDITABLE_LABELS.getOrDefault(key, key);
    }

    /** 读取组件可选配置。 */
    public static List<String> optionsOf(String key) {
        return EDITABLE_OPTIONS.getOrDefault(key, List.of());
    }

    /** 没有安装方式的组件返回 null；调用方据此禁用安装按钮 */
    public ComponentRecipe recipeOf(String code, String profile) {
        if (code == null || profile == null) {
            return null; // Map.of(...).get(null) 会 NPE
        }
        Map<String, ComponentRecipe> byProfile = RECIPES.get(code);
        return byProfile == null ? null : byProfile.get(profile);
    }

    /** 判断目录是否支持指定组件。 */
    public boolean supports(String code) {
        return RECIPES.containsKey(code);
    }

    /** 这个组件有没有**该画像**的 recipe（画像专属组件在另一个画像下是 false） */
    public boolean supportsProfile(String code, String profile) {
        return recipeOf(code, profile) != null;
    }

    /** 支持安装的组件 code（测试与自检用） */
    public Set<String> codes() {
        return RECIPES.keySet();
    }
}

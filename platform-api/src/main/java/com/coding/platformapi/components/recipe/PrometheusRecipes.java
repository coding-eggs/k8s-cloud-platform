package com.coding.platformapi.components.recipe;

import com.coding.common.security.NamespaceOwnership;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.MonitoringStorage;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.metrics.AllocationMetrics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.recipe.RecipeDefinition.BUSINESS;
import static com.coding.platformapi.components.recipe.RecipeDefinition.MANAGEMENT;
import static com.coding.platformapi.components.recipe.RecipeDefinition.field;

/** Prometheus、告警联动与管理集群 Thanos 底座的发布配置。 */
public final class PrometheusRecipes {
    private PrometheusRecipes() {
    }

    /** 两种画像都启用告警与远程写入。管理集群带共享存储后端，不开放卸载。 */
    public static RecipeDefinition definition() {
        // 业务集群默认关闭 Grafana，远程写入地址来自安装表单。
        ReleaseSpec remote = prometheusRelease(false, "${thanos.receive.url}");
        ComponentRecipe business = ComponentRecipe.builder(BUSINESS, List.of(remote))
                .supportedActions(ComponentRecipe.STANDARD_WITH_UNINSTALL)
                .platformAlerting(true)
                .thanosRemoteWrite(true)
                .build();

        // 管理集群默认开启 Grafana，在主发布之后追加 Thanos，表单预填集群内接收地址。
        ReleaseSpec local = prometheusRelease(true, THANOS_RECEIVE_IN_CLUSTER);
        ComponentRecipe management = ComponentRecipe.builder(MANAGEMENT, List.of(local, THANOS_RELEASE))
                .supportedActions(ComponentRecipe.STANDARD_ACTIONS)
                .platformAlerting(true)
                .thanosRemoteWrite(true)
                .thanosInstall(true)
                .thanosReceiveDefault(THANOS_RECEIVE_IN_CLUSTER)
                .build();

        // 监控卷的存储类、容量和节点由 MonitoringStorage 按发布生成。
        return RecipeDefinition.of(List.of(business, management),
                field("prometheus.prometheusSpec.retention", "指标保留时长（如 15d）", "指标保留"),
                field("prometheus.prometheusSpec.replicas", "Prometheus 副本数", "基础配置"),
                field("grafana.enabled", "部署 Grafana", "基础配置"),
                field("compactor.retention.resolutionRaw", "原始数据保留期", "Thanos 对象存储（管理集群）"),
                field("compactor.retention.resolution5m", "5m 降采样保留期", "Thanos 对象存储（管理集群）"),
                field("compactor.retention.resolution1h", "1h 降采样保留期", "Thanos 对象存储（管理集群）"));
    }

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
    private static ReleaseSpec prometheusRelease(boolean grafanaEnabled, String remoteWriteUrl) {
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
        // 资源分配指标规则随主发布下发，使用与查询侧一致的规则定义。
        contract.put("additionalPrometheusRulesMap", AllocationMetrics.rules());
        contract.put("alertmanager", Map.of("alertmanagerSpec", Map.of(
                "alertmanagerConfigMatcherStrategy", Map.of("type", "OnNamespaceExceptForAlertmanagerNamespace"),
                "alertmanagerConfigSelector", Map.of(),
                "alertmanagerConfigNamespaceSelector", Map.of())));
        contract.put("kubeApiServer", Map.of("enabled", false));
        contract.put("kubeControllerManager", Map.of("enabled", false));
        contract.put("kubeEtcd", Map.of("enabled", false));
        contract.put("kubeScheduler", Map.of("enabled", false));
        // CPU 信息采集默认关闭。Helm 整体替换参数列表，开启采集时仍要保留两条文件系统排除规则。
        contract.put("prometheus-node-exporter", Map.of("extraArgs", List.of(
                "--collector.filesystem.mount-points-exclude=^/(dev|proc|sys|run/containerd/.+|var/lib/docker/.+|var/lib/kubelet/.+)($|/)",
                "--collector.filesystem.fs-types-exclude=^(autofs|binfmt_misc|bpf|cgroup2?|configfs|debugfs|devpts|devtmpfs|fusectl|hugetlbfs|iso9660|mqueue|nsfs|overlay|proc|procfs|pstore|rpc_pipefs|securityfs|selinuxfs|squashfs|sysfs|tracefs|erofs)$",
                "--collector.cpu.info")));
        contract.put("crds", Map.of("enabled", true, "upgradeJob", Map.of("enabled", true)));

        return new ReleaseSpec(
                "platform-kps", "monitor", "prometheus-operator", "92.10.1",
                contract,
                prometheusEditable(grafanaEnabled)).asPrimary().withAppVersion("v0.94.1");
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
        // Prometheus 和 Alertmanager 的卷字段排在副本数与 Grafana 开关之间。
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
    private static final ReleaseSpec THANOS_RELEASE = new ReleaseSpec(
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
            thanosEditable()).withAppVersion("v0.42.4");

    /** compactor 的保留期（对象存储里留多久）；默认值来自 chart，做成表单可改 */
    private static Map<String, Object> thanosEditable() {
        Map<String, Object> editable = new LinkedHashMap<>();
        // 管理集群先列出三个 Thanos 卷，再列出不同采样精度的保留期。
        MonitoringStorage.addFields(editable, "platform-thanos");
        editable.put("compactor.retention.resolutionRaw", "30d");
        editable.put("compactor.retention.resolution5m", "90d");
        editable.put("compactor.retention.resolution1h", "365d");
        return editable;
    }
}

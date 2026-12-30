package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.k8sserver.components.PlatformAlertingObjects;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;
import static com.coding.k8sserver.components.install.UninstallResources.name;
import static com.coding.k8sserver.components.install.UninstallResources.namespace;

/** 只卸载业务集群的监控发布，平台默认规则和租户、网格、采集器自行创建的规则分开判断。 */
final class PrometheusUninstall {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final String NS = ComponentReleases.PROMETHEUS.namespace();
    private static final String PREFIX = "platform-kps-kube-promethe-";
    private static final String OPERATOR = PREFIX + "operator";
    private static final String STATE = "platform-kps-kube-state-metrics";
    private static final String NODE = "platform-kps-prometheus-node-exporter";
    static final UninstallObject PROM = new UninstallObject("Prometheus", NS, PREFIX + "prometheus");
    static final UninstallObject ALERT = new UninstallObject("Alertmanager", NS, PREFIX + "alertmanager");
    private static final UninstallObject WEBHOOK = new UninstallObject("AlertmanagerConfig", NS,
            PlatformAlertingObjects.CONFIG_NAME);
    private static final String GROUP = ".monitoring.coreos.com";
    private static final Set<String> TYPES = Set.of("alertmanagerconfigs", "alertmanagers", "podmonitors",
            "probes", "prometheusagents", "prometheuses", "prometheusrules", "scrapeconfigs",
            "servicemonitors", "thanosrulers");
    private static final Set<String> SERVICES = Set.of(OPERATOR, STATE, NODE, PROM.name(), ALERT.name());
    private static final Set<String> SYSTEM = Set.of(PREFIX + "coredns", PREFIX + "kube-proxy");

    // 固定配方 92.10.1 的渲染名称，包含平台配额记录规则。Chart 升级时需要对照渲染结果复核。
    private static final Set<String> RULES = Set.of(
            "alertmanager.rules", "config-reloaders", "general.rules", "k8s.rules.container-cpu-usage-second",
            "k8s.rules.container-memory-cache", "k8s.rules.container-memory-rss",
            "k8s.rules.container-memory-swap", "k8s.rules.container-memory-working-s",
            "k8s.rules.container-resource", "k8s.rules.pod-owner", "kube-prometheus-general.rules",
            "kube-prometheus-node-recording.rules", "kube-state-metrics", "kubelet.rules", "kubernetes-apps",
            "kubernetes-resources", "kubernetes-storage", "kubernetes-system", "kubernetes-system-apiserver",
            "kubernetes-system-kube-proxy", "kubernetes-system-kubelet", "node-exporter",
            "node-exporter.rules", "node-network", "node.rules", "platform-allocation", "prometheus",
            "prometheus-operator");

    private PrometheusUninstall() {
    }

    static void check(UninstallResources resources, String clusterId) {
        // 监控 CRD 由 Chart 的 crds 目录和升级 Job 安装，不能出现在 Helm 将要删除的清单内。
        verifyRelease(resources);
        // 仅将当前修订中已核实的监控对象排除在业务使用者之外。
        boolean webhook = checkMonitoring(resources, clusterId);
        // 保留两个根对象的 UID，清理期间继续识别它们的工作负载，逐步核实卷保留策略与直接使用者。
        JsonNode prometheus = resources.require(PROM.kind(), NS, PROM.name());
        JsonNode manager = resources.require(ALERT.kind(), NS, ALERT.name());
        PrometheusConsumers.check(resources, prometheus, manager);
        // 先等监控实例清理完成，再移除 Operator。平台后置的告警路由没有随 Helm 发布。
        List<UninstallObject> targets = webhook ? List.of(PROM, ALERT, WEBHOOK) : List.of(PROM, ALERT);
        resources.beforeHelm(targets, remaining -> {
            verifyRelease(remaining);
            checkMonitoring(remaining, clusterId);
            // 每一步清理期间都有可能新增采集目标、告警配置或改写卷回收策略。
            PrometheusConsumers.check(remaining, prometheus, manager);
        });
    }

    private static void verifyRelease(UninstallResources resources) {
        resources.verify(Set.of(), PrometheusUninstall::allowed);
        resources.require("Deployment", NS, OPERATOR);
        resources.require("Deployment", NS, STATE);
        resources.require("DaemonSet", NS, NODE);
        // 共享 CRD 不能跟随发布资源被垃圾回收。缺失任何约定类型时无法确定用户清单完整。
        for (String plural : TYPES) {
            JsonNode crd = resources.definitions().get(plural + GROUP);
            if (crd == null || crd.at("/metadata/ownerReferences").size() > 0) {
                throw invalid(plural + GROUP);
            }
        }
    }

    private static boolean allowed(UninstallObject key) {
        String name = key.name();
        boolean monitor = NS.equals(key.namespace());
        return switch (key.kind()) {
            case "ServiceAccount" -> monitor && SERVICES.contains(name);
            case "Service" -> monitor && SERVICES.contains(name)
                    || "kube-system".equals(key.namespace()) && SYSTEM.contains(name);
            case "Secret" -> monitor && (("alertmanager-" + ALERT.name()).equals(name)
                    || (PROM.name() + "-token").equals(name));
            case "ClusterRole", "ClusterRoleBinding" -> Set.of(STATE, OPERATOR, PROM.name()).contains(name);
            case "MutatingWebhookConfiguration", "ValidatingWebhookConfiguration" -> (PREFIX + "admission").equals(name);
            case "Deployment" -> monitor && (STATE.equals(name) || OPERATOR.equals(name));
            case "DaemonSet" -> monitor && NODE.equals(name);
            case "Prometheus", "Alertmanager" -> PROM.equals(key) || ALERT.equals(key);
            case "PrometheusRule" -> monitor && name.startsWith(PREFIX)
                    && RULES.contains(name.substring(PREFIX.length()));
            case "ServiceMonitor" -> monitor && (SERVICES.contains(name) || SYSTEM.contains(name)
                    || (PREFIX + "kubelet").equals(name));
            default -> false;
        };
    }

    private static boolean checkMonitoring(UninstallResources resources, String clusterId) {
        // 双向检查，未进入清单的外部规则和列表中缺少的受管对象都不允许被忽略。
        Set<UninstallObject> pending = new HashSet<>();
        for (UninstallObject key : resources.declaredObjects()) {
            if (key.version().startsWith("monitoring.coreos.com/")) {
                pending.add(key);
            }
        }
        boolean webhook = false;
        for (String crd : resources.definitions().keySet()) {
            if (crd.endsWith(GROUP)) {
                webhook |= checkInstances(resources, clusterId, crd, pending);
            }
        }
        if (!pending.isEmpty()) {
            throw invalid("监控资源");
        }
        return webhook;
    }

    private static boolean checkInstances(UninstallResources resources, String clusterId, String crd,
                                          Set<UninstallObject> pending) {
        boolean webhook = false;
        for (JsonNode item : resources.instances(crd)) {
            String kind = item.path("kind").asString();
            UninstallObject key = new UninstallObject(kind, namespace(item), name(item));
            if (WEBHOOK.equals(key) && platformRoute(item, clusterId)) {
                // 只有平台的固定路由和当前集群回调可以纳入清理，告警令牌本身保留。
                resources.auxiliary(WEBHOOK, item, "prometheus-operator");
                webhook = true;
                continue;
            }
            if (!pending.remove(key) || !resources.contains(kind, item)) {
                throw busy(kind, item);
            }
            // 默认规则也可能被管理员改成业务规则，不能只靠名称或 Helm 标签豁免。
            checkSpec(resources.declaredSpec(key), key, item);
        }
        return webhook;
    }

    private static void checkSpec(JsonNode declared, UninstallObject key, JsonNode item) {
        JsonNode spec = item.path("spec");
        if (PROM.equals(key)) {
            // 业务集群的唯一远程写入目标是安装时提交的 Thanos Receive。接收端或额外流向单独阻断。
            JsonNode writes = spec.path("remoteWrite");
            if (!writes.isArray() || writes.size() != 1 || writes.get(0).path("url").asString("").isBlank()
                    || !declared.path("remoteWrite").equals(writes) || spec.hasNonNull("additionalScrapeConfigs")
                    || spec.hasNonNull("additionalAlertManagerConfigs") || spec.hasNonNull("additionalAlertRelabelConfigs")
                    || spec.path("remoteRead").size() > 0 || spec.path("enableRemoteWriteReceiver").asBoolean(false)
                    || spec.path("enableOTLPReceiver").asBoolean(false) || spec.hasNonNull("thanos")
                    || !declared.path("alerting").equals(spec.path("alerting"))) {
                throw busy(key.kind(), item);
            }
            return;
        }
        if (ALERT.equals(key)) {
            if (spec.hasNonNull("configSecret") || spec.hasNonNull("alertmanagerConfiguration")
                    || spec.path("additionalPeers").size() > 0) {
                throw busy(key.kind(), item);
            }
            return;
        }
        if (!declared.equals(spec)) {
            throw busy(key.kind(), item);
        }
    }

    /** 仅认可平台实际下发的完整路由结构，URL 中禁止账号、额外参数和其他集群标识。 */
    private static boolean platformRoute(JsonNode item, String clusterId) {
        String url = item.at("/spec/receivers/0/webhookConfigs/0/url").asString("");
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException malformed) {
            // 无效回调作为外部配置阻断，地址与解析异常均不进入提示。
            return false;
        }
        if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null
                || !"/api/alert/webhook".equals(uri.getRawPath())
                || !("clusterId=" + clusterId).equals(uri.getRawQuery())) {
            return false;
        }
        // 与安装用的生成器共用一份规范，包括分组策略、凭据引用和接收器个数。
        GenericKubernetesResource expected = PlatformAlertingObjects.alertmanagerConfig(NS, url);
        return item.path("spec").equals(JSON.valueToTree(expected.getAdditionalProperties().get("spec")));
    }
}

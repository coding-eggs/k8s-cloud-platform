package com.coding.k8sserver.components.install;

import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.coding.k8sserver.components.install.PrometheusUninstall.ALERT;
import static com.coding.k8sserver.components.install.PrometheusUninstall.NS;
import static com.coding.k8sserver.components.install.PrometheusUninstall.PROM;
import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;
import static com.coding.k8sserver.components.install.UninstallResources.name;
import static com.coding.k8sserver.components.install.UninstallResources.namespace;
import static com.coding.k8sserver.components.install.UninstallWorkloads.controlledBy;

/** 监控栈以外的直接数据源引用，以及可能跟随 StatefulSet 删除的持久卷。 */
final class PrometheusConsumers {
    private static final String PROM_STS = "prometheus-" + PROM.name();
    private static final String ALERT_STS = "alertmanager-" + ALERT.name();
    private static final Set<String> AUTOSCALING = Set.of("scaledobjects.keda.sh", "scaledjobs.keda.sh");
    private static final Pattern ENDPOINT = Pattern.compile("(?i)(?<![a-z0-9.-])(?:prometheus-operated|"
            + "alertmanager-operated|" + PROM.name() + "|" + ALERT.name() + ")(?:\\.monitor\\b|(?![a-z0-9.-]))");

    private PrometheusConsumers() {
    }

    static void check(UninstallResources resources, JsonNode prometheus, JsonNode alertmanager) {
        // 控制器按自定义资源生成工作负载。声明和现有 StatefulSet 都不能带有自动删卷策略。
        requireRetention(prometheus);
        requireRetention(alertmanager);
        Map<String, String> controllers = Map.of(PROM.name(), prometheus.at("/metadata/uid").asString(),
                ALERT.name(), alertmanager.at("/metadata/uid").asString());
        Set<String> owners = Set.copyOf(controllers.values());
        for (JsonNode claim : resources.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims")) {
            if (atRisk(claim, owners)) {
                throw busy("PersistentVolumeClaim", claim);
            }
        }
        // 监控进程本身会配置所在服务的 URL，仅豁免属主链可以追溯到本次实例的工作负载。
        Map<String, String> managed = managedStatefulSets(resources, controllers);
        checkClients(resources, managed);
    }

    private static boolean atRisk(JsonNode claim, Set<String> owners) {
        JsonNode refs = claim.at("/metadata/ownerReferences");
        if (namespace(claim).isBlank() || !refs.isMissingNode() && !refs.isArray()) {
            throw invalid("PersistentVolumeClaim");
        }
        if (!NS.equals(namespace(claim))) {
            return false;
        }
        // 默认持久卷应独立保留。带控制器引用的同名卷或重命名后仍挂在本栈下的卷不能随卸载回收。
        if (belongsToStack(claim) && (refs.size() > 0 || claim.path("metadata").hasNonNull("deletionTimestamp"))) {
            return true;
        }
        return refs.values().stream().anyMatch(ref -> owners.contains(ref.path("uid").asString(""))
                || ref.path("name").asString("").startsWith(PROM_STS)
                || ref.path("name").asString("").startsWith(ALERT_STS));
    }

    private static boolean belongsToStack(JsonNode item) {
        String name = name(item);
        JsonNode labels = item.at("/metadata/labels");
        return name.startsWith(PROM_STS) || name.startsWith(ALERT_STS)
                || PROM.name().equals(labels.path("prometheus").asString(""))
                || ALERT.name().equals(labels.path("alertmanager").asString(""))
                || PROM.name().equals(labels.path("app.kubernetes.io/instance").asString(""))
                || ALERT.name().equals(labels.path("app.kubernetes.io/instance").asString(""));
    }

    private static void requireRetention(JsonNode item) {
        JsonNode policy = item.at("/spec/persistentVolumeClaimRetentionPolicy");
        if (!policy.isMissingNode() && (!policy.isObject()
                || !"Retain".equals(policy.path("whenDeleted").asString("Retain"))
                || !"Retain".equals(policy.path("whenScaled").asString("Retain")))) {
            throw invalid("持久卷保留策略");
        }
    }

    private static Map<String, String> managedStatefulSets(UninstallResources resources, Map<String, String> owners) {
        Map<String, String> managed = new HashMap<>();
        for (JsonNode set : resources.list("apps/v1", "StatefulSet", "statefulsets")) {
            if (!NS.equals(namespace(set)) || !belongsToStack(set)) {
                continue;
            }
            requireRetention(set);
            String uid = set.at("/metadata/uid").asString("");
            String kind = name(set).startsWith(PROM_STS) ? PROM.kind() : ALERT.kind();
            if (uid.isBlank() || !controlledBy(set, "monitoring.coreos.com/v1", kind, owners)
                    || managed.putIfAbsent(name(set), uid) != null) {
                throw invalid("StatefulSet");
            }
        }
        return managed;
    }

    private static void checkClients(UninstallResources resources, Map<String, String> managed) {
        // 已运行的伸缩任务、缩容和暂停模板也会在未来重新访问监控地址。
        UninstallWorkloads.check(resources, work -> usesMonitoring(work, managed));
        for (JsonNode config : resources.list("v1", "ConfigMap", "configmaps")) {
            if (referencesEndpoint(config.path("data"))) {
                throw busy("ConfigMap", config);
            }
        }
        for (String crd : AUTOSCALING) {
            if (resources.definitions().containsKey(crd)) {
                checkAutoscaling(resources.instances(crd));
            }
        }
    }

    private static boolean usesMonitoring(UninstallWorkloads.Workload work, Map<String, String> managed) {
        if (!referencesEndpoint(work.template().path("spec"))) {
            return false;
        }
        JsonNode resource = work.resource();
        if (!NS.equals(namespace(resource))) {
            return true;
        }
        // 仅凭同名前缀或自填标签无法豁免直接使用数据源的工作负载。
        return switch (work.kind()) {
            case "StatefulSet" -> !resource.at("/metadata/uid").asString("").equals(managed.get(name(resource)));
            case "Pod" -> !controlledBy(resource, "apps/v1", "StatefulSet", managed);
            default -> true;
        };
    }

    private static void checkAutoscaling(JsonNode scalers) {
        for (JsonNode scaler : scalers) {
            if (referencesEndpoint(scaler.path("spec"))) {
                throw busy(scaler.path("kind").asString(), scaler);
            }
        }
    }

    private static boolean referencesEndpoint(JsonNode config) {
        return ENDPOINT.matcher(config.toString()).find();
    }
}

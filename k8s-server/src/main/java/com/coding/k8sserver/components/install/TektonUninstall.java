package com.coding.k8sserver.components.install;

import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.coding.k8sserver.components.install.TektonDependents.TARGET;
import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;
import static com.coding.k8sserver.components.install.UninstallResources.name;

/** Tekton 两遍发布共用一个 Operator。只清理当前发布的 config，不直接删除业务 CR 或 CRD。 */
final class TektonUninstall {
    private static final String NS = "tekton-operator";
    private static final String OPERATOR = ".operator.tekton.dev";
    private static final UninstallObject CONFIG = new UninstallObject("TektonConfig", "", "config");
    private static final Set<String> DEFINITIONS = Set.of("manualapprovalgates", "openshiftpipelinesascodes",
                    "tektonchains", "tektonconfigs", "tektondashboards", "tektoninstallersets", "tektonpipelines",
                    "tektonresults", "tektontriggers", "tektonpruners", "tektonschedulers",
                    "tektonmulticlusterproxyaaes", "syncerservices").stream()
            .map(plural -> plural + OPERATOR).collect(Collectors.toUnmodifiableSet());
    private static final Set<String> PIPELINES = Set.of("pipelines.tekton.dev", "pipelineruns.tekton.dev",
            "tasks.tekton.dev", "taskruns.tekton.dev");

    private TektonUninstall() {
    }

    static void check(UninstallResources resources) {
        // Operator 的 13 项模板 CRD 全部保留，业务 CRD 还需按现场提供的版本逐类检查。
        resources.verify(DEFINITIONS, TektonUninstall::allowed);
        resources.require("Deployment", NS, NS);
        resources.require("Deployment", NS, NS + "-webhook");
        JsonNode config = resources.require("TektonConfig", "", "config");
        // 不接管管理员手工改指其他命名空间的配置，关键流水线类型缺失也不能据此推断空闲。
        if (!TARGET.equals(config.at("/spec/targetNamespace").asString(""))
                || !Set.of("lite", "basic", "all").contains(config.at("/spec/profile").asString(""))
                || !resources.definitions().keySet().containsAll(PIPELINES)) {
            throw invalid("TektonConfig");
        }
        // 子控制器只有通过 UID 逐级追溯到本发布的 config 才允许随配置清理。
        String targetUid = checkConsumers(resources, config);
        // Helm 可能先卸载 Deployment。等待 Operator 处理完配置并重新检查后才能删除控制器。
        resources.beforeHelm(List.of(CONFIG), remaining -> {
            // 终结器先请求删除子组件，返回时业务定义和子组件仍可能处于退出状态。
            TektonDependents.awaitFinalizers(remaining, resources.observed().keySet());
            remaining.verify(DEFINITIONS, TektonUninstall::allowed);
            // 孤立根配置后命名空间必须仍是原对象，且不能再挂在刚删除的属主下。
            if (!targetUid.equals(checkConsumers(remaining, null))) {
                throw invalid("Namespace " + TARGET);
            }
        });
    }

    private static boolean allowed(UninstallObject object) {
        String name = object.name();
        return switch (object.kind()) {
            case "TektonConfig" -> object.equals(CONFIG);
            case "ClusterRole" -> NS.equals(name) || "tekton-config-read-role".equals(name);
            case "ClusterRoleBinding" -> NS.equals(name) || "tekton-config-read-rolebinding".equals(name);
            case "Role", "RoleBinding" -> NS.equals(object.namespace()) && (NS + "-info").equals(name);
            case "Secret" -> NS.equals(object.namespace()) && (NS + "-webhook-certs").equals(name);
            case "ConfigMap" -> NS.equals(object.namespace())
                    && Set.of(NS + "-config-logging", NS + "-observability").contains(name);
            case "ServiceAccount" -> NS.equals(object.namespace()) && NS.equals(name);
            case "Service", "Deployment" -> NS.equals(object.namespace())
                    && (NS.equals(name) || (NS + "-webhook").equals(name));
            default -> false;
        };
    }

    /** 安装规格与 Operator 版本决定当前可用的 API，动态检查 Task、Run、Trigger 等全部已注册类型。 */
    private static String checkConsumers(UninstallResources resources, JsonNode config) {
        Map<String, JsonNode> managed = new HashMap<>();
        for (String crd : resources.definitions().keySet()) {
            if (!crd.endsWith(".tekton.dev") || config != null && TektonDependents.INTERCEPTORS.equals(crd)) {
                continue;
            }
            // 按实际存储版本跨命名空间读取，非本发布管理的类型有任意实例就阻断。
            JsonNode instances = resources.instances(crd);
            String kind = resources.definitions().get(crd).at("/spec/names/kind").asString();
            if (!instances.isEmpty() && (!DEFINITIONS.contains(crd) || config == null)) {
                throw busy(kind, instances.get(0));
            }
            // 生成的 InstallerSet 可能先于其属主出现在清单中，先收齐再校验，不能依赖返回顺序。
            collectManaged(managed, kind, instances);
        }
        if (config == null) {
            return TektonDependents.namespaceUid(resources, managed);
        }
        String root = config.at("/metadata/uid").asString();
        if (!managed.containsKey(root) || !resources.contains("TektonConfig", managed.get(root))) {
            throw invalid("TektonConfig");
        }
        for (JsonNode child : managed.values()) {
            // 按名称、类型和 UID 逐级确认同一个根，外部配置、孤儿和环均不允许随发布删除。
            requireOwned(child, root, managed);
            resources.observe(child);
        }
        // 内置拦截器也要有确定的 Trigger 属主。终结器可能独立清理业务 API。
        TektonDependents.checkInterceptors(resources, managed);
        TektonDependents.checkDefinitions(resources, managed);
        return TektonDependents.namespaceUid(resources, managed);
    }

    private static void collectManaged(Map<String, JsonNode> managed, String kind, JsonNode instances) {
        for (JsonNode instance : instances) {
            String uid = instance.at("/metadata/uid").asString("");
            if (uid.isBlank() || !kind.equals(instance.path("kind").asString(""))
                    || instance.at("/metadata/deletionTimestamp").isString()
                    || managed.putIfAbsent(uid, instance) != null) {
                throw invalid(kind);
            }
        }
    }

    private static void requireOwned(JsonNode child, String root, Map<String, JsonNode> managed) {
        Set<String> visited = new HashSet<>();
        JsonNode current = child;
        while (!root.equals(current.at("/metadata/uid").asString())) {
            String kind = current.path("kind").asString("");
            if ("TektonConfig".equals(kind) || !visited.add(current.at("/metadata/uid").asString())
                    || !TARGET.equals(current.at("/spec/targetNamespace").asString(TARGET))) {
                throw busy(kind, current);
            }
            current = TektonDependents.controller(current, managed);
        }
    }
}

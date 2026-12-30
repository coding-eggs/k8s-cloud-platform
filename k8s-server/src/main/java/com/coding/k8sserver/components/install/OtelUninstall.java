package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.k8sserver.components.OtelServiceMonitorObjects;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;
import static com.coding.k8sserver.components.install.UninstallResources.name;
import static com.coding.k8sserver.components.install.UninstallResources.namespace;
import static com.coding.k8sserver.components.install.UninstallWorkloads.controlledBy;

/** 仅卸载业务集群内的采集栈。集群中保留四类 CRD，外部追踪后端和 ES 凭据不进入清理清单。 */
final class OtelUninstall {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String NS = ComponentReleases.OTEL.namespace();
    private static final String OPERATOR = "platform-otel-operator-opentelemetry-operator";
    private static final String MONITOR = "monitor";
    private static final String INSTRUMENTATION = "Instrumentation";
    private static final String COLLECTOR = "OpenTelemetryCollector";
    private static final String GATEWAY = OtelServiceMonitorObjects.NAME;
    private static final String SERVICE = OtelServiceMonitorObjects.SERVICE_NAME;
    private static final String TELEMETRY = "telemetries.telemetry.istio.io";
    private static final String MONITORS = "servicemonitors.monitoring.coreos.com";
    private static final Set<String> DEFINITIONS = Set.of("instrumentations.opentelemetry.io",
            "opentelemetrycollectors.opentelemetry.io", "opampbridges.opentelemetry.io",
            "targetallocators.opentelemetry.io");
    private static final List<UninstallObject> PLATFORM = List.of(
            new UninstallObject(INSTRUMENTATION, MONITOR, "platform-instrumentation"),
            new UninstallObject(INSTRUMENTATION, MONITOR, "platform-instrumentation-logs"),
            new UninstallObject(INSTRUMENTATION, MONITOR, "platform-instrumentation-all"),
            new UninstallObject(COLLECTOR, MONITOR, "platform-otel-sidecar"),
            new UninstallObject(COLLECTOR, MONITOR, GATEWAY));
    private static final UninstallObject RULE = new UninstallObject("ServiceMonitor", MONITOR, GATEWAY);

    private OtelUninstall() {
    }

    static void check(UninstallResources resources) {
        // 只有第二遍发布中的五个固定对象都能与现场对应时，才可将它们视为组件自身的配置。
        checkRelease(resources);
        // 后续即使网关刚被删除，也只能豁免原 Collector 尚在退出的工作负载。
        String gatewayUid = resources.require(COLLECTOR, MONITOR, GATEWAY).at("/metadata/uid").asString();
        checkConsumers(resources, PLATFORM, gatewayUid);
        List<UninstallObject> targets = new ArrayList<>(PLATFORM);
        // 网关的自监控规则按安装时的 CRD 情况后置创建，不能仅凭名字认领。
        if (hasManagedMonitor(resources)) {
            targets.add(RULE);
        }
        // 保持控制器在线直到采集器及其终结器清理完毕，随后重查所有引用和发布身份。
        resources.beforeHelm(targets, remaining -> afterCleanup(remaining, gatewayUid));
    }

    private static void afterCleanup(UninstallResources remaining, String gatewayUid) {
        checkRelease(remaining);
        // 每项清理后只允许本轮尚未移除的对象，已删对象重建或后置规则重新出现都会使版本不符。
        Set<UninstallObject> declared = remaining.declaredObjects();
        checkConsumers(remaining, PLATFORM.stream().filter(declared::contains).toList(), gatewayUid);
        hasManagedMonitor(remaining);
    }

    private static void checkRelease(UninstallResources resources) {
        resources.verify(DEFINITIONS, OtelUninstall::allowed);
        resources.require("Deployment", NS, OPERATOR);
    }

    /** 卸载 OTel 后不改写保留的 CRD。后续卸载 cert-manager 时核实该转换入口已经停用。 */
    static boolean isRetainedConverter(UninstallResources resources, String kind, JsonNode definition) {
        if (!"CustomResourceDefinition".equals(kind)
                || !"opentelemetrycollectors.opentelemetry.io".equals(name(definition))
                || !isPlatformConverter(definition) || !resources.definitions().keySet().containsAll(DEFINITIONS)) {
            return false;
        }
        // 仅当四个定义均保留原发布归属、没有使用者且发布历史已经清空时，旧注解才不代表活跃请求。
        for (String crd : DEFINITIONS) {
            if (!retainedDefinition(resources.definitions().get(crd)) || !resources.instances(crd).isEmpty()) {
                return false;
            }
        }
        ComponentReleaseGuard guard = new ComponentReleaseGuard("otel-operator", "OpenTelemetry", ComponentReleases.OTEL);
        if (!guard.history(resources.client()).isEmpty()) {
            return false;
        }
        // Helm 已清除记录时后台对象仍可能处于终止中，转换 Service 和控制器也需要明确消失。
        JsonNode services = resources.list("v1", "Service", "services");
        JsonNode deployments = resources.list("apps/v1", "Deployment", "deployments");
        return services.values().stream().noneMatch(item -> NS.equals(namespace(item))
                && (OPERATOR + "-webhook").equals(name(item)))
                && deployments.values().stream().noneMatch(item -> NS.equals(namespace(item))
                && OPERATOR.equals(name(item)));
    }

    private static boolean isPlatformConverter(JsonNode definition) {
        JsonNode annotations = definition.at("/metadata/annotations");
        JsonNode client = definition.at("/spec/conversion/webhook/clientConfig");
        JsonNode service = client.path("service");
        return (NS + "/" + OPERATOR + "-serving-cert").equals(annotations.path("cert-manager.io/inject-ca-from")
                .asString("")) && !annotations.has("cert-manager.io/inject-ca-from-secret")
                && !annotations.has("cert-manager.io/inject-apiserver-ca")
                && "Webhook".equals(definition.at("/spec/conversion/strategy").asString(""))
                && !client.hasNonNull("url") && NS.equals(service.path("namespace").asString(""))
                && (OPERATOR + "-webhook").equals(service.path("name").asString(""))
                && "/convert".equals(service.path("path").asString("")) && service.path("port").asInt(-1) == 443;
    }

    private static boolean retainedDefinition(JsonNode definition) {
        JsonNode annotations = definition.at("/metadata/annotations");
        return "keep".equals(annotations.path("helm.sh/resource-policy").asString(""))
                && "Helm".equals(definition.at("/metadata/labels/app.kubernetes.io~1managed-by").asString(""))
                && NS.equals(annotations.path("meta.helm.sh/release-namespace").asString(""))
                && ComponentReleases.OTEL.releaseName().equals(annotations.path("meta.helm.sh/release-name").asString(""))
                && definition.at("/metadata/ownerReferences").isEmpty();
    }

    private static boolean allowed(UninstallObject object) {
        String name = object.name();
        boolean operator = NS.equals(object.namespace());
        return switch (object.kind()) {
            case INSTRUMENTATION, COLLECTOR -> PLATFORM.contains(object);
            case "ClusterRole", "ClusterRoleBinding" -> (GATEWAY + "-metadata").equals(name)
                    || (OPERATOR + "-manager").equals(name)
                    || "ClusterRole".equals(object.kind()) && (OPERATOR + "-metrics").equals(name);
            case "Role", "RoleBinding" -> operator && (OPERATOR + "-leader-election").equals(name);
            case "Deployment" -> operator && OPERATOR.equals(name);
            case "Service" -> operator && (OPERATOR.equals(name) || (OPERATOR + "-webhook").equals(name));
            case "ServiceAccount" -> operator && "opentelemetry-operator".equals(name);
            case "Certificate" -> operator && (OPERATOR + "-serving-cert").equals(name);
            case "Issuer" -> operator && (OPERATOR + "-selfsigned-issuer").equals(name);
            case "MutatingWebhookConfiguration" -> (OPERATOR + "-mutation").equals(name);
            case "ValidatingWebhookConfiguration" -> (OPERATOR + "-validation").equals(name);
            default -> false;
        };
    }

    private static void checkConsumers(UninstallResources resources, List<UninstallObject> expected,
                                       String gatewayUid) {
        // 检查所有已注册的 OTel API，包括不在本发布清单中的扩展类型。
        Set<UninstallObject> pending = new HashSet<>(expected);
        for (String crd : resources.definitions().keySet()) {
            if (crd.endsWith(".opentelemetry.io")) {
                checkInstances(resources, crd, pending);
            }
        }
        if (!pending.isEmpty()) {
            throw invalid("OTel");
        }
        // 命名空间可统一开启注入，空命名空间也可能已有生效配置。
        for (JsonNode ns : resources.list("v1", "Namespace", "namespaces")) {
            if (injected(ns)) {
                throw busy("Namespace", ns);
            }
        }
        // 模板包括缩容到零及暂停的负载。无需注入的 SDK 也可直接向采集网关发送数据。
        UninstallWorkloads.check(resources, new GatewayWorkloads(gatewayUid)::usesGateway);
        checkDestinations(resources);
    }

    private static void checkInstances(UninstallResources resources, String crd, Set<UninstallObject> pending) {
        for (JsonNode item : resources.instances(crd)) {
            String kind = item.path("kind").asString();
            UninstallObject key = new UninstallObject(kind, namespace(item), name(item));
            if (!pending.remove(key) || !resources.contains(kind, item)) {
                throw busy(kind, item);
            }
            if (COLLECTOR.equals(kind)) {
                // 不能把已经改造成有状态采集器的同名对象当作原来的无状态网关。
                String mode = GATEWAY.equals(key.name()) ? "deployment" : "sidecar";
                requireMode(item, mode);
            }
        }
    }

    private static void requireMode(JsonNode collector, String mode) {
        if (!mode.equals(collector.at("/spec/mode").asString(""))) {
            throw invalid(COLLECTOR);
        }
    }

    /** 每次扫描单独跟踪本发布网关的属主链。网关自己的 ServiceAccount 与采集服务同名。 */
    private static final class GatewayWorkloads {
        private final Map<String, String> collectors;
        private final Map<String, String> deployments = new HashMap<>();
        private final Map<String, String> replicas = new HashMap<>();

        private GatewayWorkloads(String gatewayUid) {
            collectors = Map.of(GATEWAY, gatewayUid);
        }

        boolean usesGateway(UninstallWorkloads.Workload work) {
            // 注入依赖单独检查。只有对自身服务名的引用可按控制器身份豁免。
            if (injected(work.resource()) || injected(work.template())) {
                return true;
            }
            // 无自引用的上级对象也要登记，后续 Pod 的归属必须可以追溯到当前 Collector。
            boolean managed = belongsToGateway(work);
            return !managed && mentionsService(work.template().path("spec").toString());
        }

        private boolean belongsToGateway(UninstallWorkloads.Workload work) {
            JsonNode item = work.resource();
            if (!MONITOR.equals(namespace(item))) {
                return false;
            }
            return switch (work.kind()) {
                case "Deployment" -> SERVICE.equals(name(item))
                        && controlledBy(item, "opentelemetry.io/v1beta1", COLLECTOR, collectors)
                        && track(deployments, item);
                case "ReplicaSet" -> controlledBy(item, "apps/v1", "Deployment", deployments)
                        && track(replicas, item);
                case "Pod" -> controlledBy(item, "apps/v1", "ReplicaSet", replicas);
                default -> false;
            };
        }

        private static boolean track(Map<String, String> controllers, JsonNode item) {
            String uid = item.at("/metadata/uid").asString("");
            if (uid.isBlank() || controllers.putIfAbsent(name(item), uid) != null) {
                throw invalid(item.path("kind").asString());
            }
            return true;
        }
    }

    private static boolean mentionsService(String value) {
        return value.toLowerCase(Locale.ROOT).contains(SERVICE);
    }

    private static boolean injected(JsonNode resource) {
        for (Map.Entry<String, JsonNode> entry : resource.at("/metadata/annotations").properties()) {
            String key = entry.getKey();
            if ("platform.coding/otel-log-file".equals(key)
                    || (key.startsWith("instrumentation.opentelemetry.io/inject-")
                    || "sidecar.opentelemetry.io/inject".equals(key))
                    && !"false".equalsIgnoreCase(entry.getValue().asString(""))) {
                return true;
            }
        }
        return false;
    }

    /** 平台的 Istio 配方固定声明 provider。实际追踪由 Telemetry 引用或网格默认配置启用。 */
    private static void checkDestinations(UninstallResources resources) {
        for (JsonNode config : resources.list("v1", "ConfigMap", "configmaps")) {
            if (referencesGateway(config)) {
                throw busy("ConfigMap", config);
            }
        }
        if (!resources.definitions().containsKey(TELEMETRY)) {
            return;
        }
        for (JsonNode rule : resources.instances(TELEMETRY)) {
            if (usesProvider(rule)) {
                throw busy("Telemetry", rule);
            }
        }
    }

    private static boolean referencesGateway(JsonNode config) {
        for (Map.Entry<String, JsonNode> entry : config.path("data").properties()) {
            String value = entry.getValue().asString("");
            String lower = value.toLowerCase(Locale.ROOT);
            boolean mesh = "istio-system".equals(namespace(config)) && "istio".equals(name(config))
                    && "mesh".equals(entry.getKey()) && value.contains("extensionProviders:")
                    && value.contains("platform-otel") && !value.contains("defaultProviders:")
                    && lower.indexOf(SERVICE) == lower.lastIndexOf(SERVICE);
            if (!mesh && lower.contains(SERVICE)) {
                return true;
            }
        }
        return false;
    }

    private static boolean usesProvider(JsonNode rule) {
        for (JsonNode trace : rule.at("/spec/tracing")) {
            if (trace.path("providers").values().stream()
                    .anyMatch(provider -> "platform-otel".equals(provider.path("name").asString("")))) {
                return true;
            }
        }
        return false;
    }

    /** 按平台原有生成器比对完整采集规格，允许其他与采集网关无关的业务规则继续存在。 */
    private static boolean hasManagedMonitor(UninstallResources resources) {
        if (!resources.definitions().containsKey(MONITORS)) {
            return false;
        }
        boolean found = false;
        GenericKubernetesResource rule = OtelServiceMonitorObjects.build(MONITOR);
        JsonNode expected = JSON.valueToTree(rule.getAdditionalProperties().get("spec"));
        for (JsonNode monitor : resources.instances(MONITORS)) {
            if (MONITOR.equals(namespace(monitor)) && GATEWAY.equals(name(monitor))
                    && expected.equals(monitor.path("spec"))) {
                resources.auxiliary(RULE, monitor, "otel-operator");
                found = true;
                continue;
            }
            if (MONITOR.equals(namespace(monitor)) && GATEWAY.equals(name(monitor))
                    || mentionsService(monitor.path("spec").toString())) {
                throw busy(RULE.kind(), monitor);
            }
        }
        return found;
    }
}

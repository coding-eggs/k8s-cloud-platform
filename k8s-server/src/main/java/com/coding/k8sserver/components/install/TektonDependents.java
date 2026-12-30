package com.coding.k8sserver.components.install;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import tools.jackson.databind.JsonNode;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;
import static com.coding.k8sserver.components.install.UninstallResources.name;

/** TektonConfig 的终结器会移除子组件，子组件也会删除各自的业务 CRD。保护目标命名空间及外部定义。 */
final class TektonDependents {
    static final String TARGET = "tekton-pipelines";
    static final String INTERCEPTORS = "clusterinterceptors.triggers.tekton.dev";
    private static final String VERSION = "operator.tekton.dev/v1alpha1";
    private static final Set<String> BUILT_IN = Set.of("cel", "bitbucket", "gitlab", "github", "slack");

    private TektonDependents() {
    }

    /** 根配置的终结器可能在子资源终结器之前返回。只等待已核实且进入删除状态的旧对象，不再发送删除。 */
    static void awaitFinalizers(UninstallResources remaining, Set<String> originalUids) {
        long started = System.nanoTime();
        while (finalizing(remaining, originalUids)) {
            if (System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(90)) {
                throw invalid("Tekton 终结器");
            }
            try {
                TimeUnit.SECONDS.sleep(1);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw FailureDiagnostics.technical(EnumResponseType.ERROR, "等待 Tekton 终结器时中断", interrupted);
            }
            // 下一轮重新确认已注册类型，避免对已经退出的 API 反复发请求。
            remaining.refreshDefinitions();
        }
    }

    private static boolean finalizing(UninstallResources remaining, Set<String> originalUids) {
        boolean pending = false;
        for (String crd : remaining.definitions().keySet()) {
            if (!crd.endsWith(".tekton.dev")) {
                continue;
            }
            JsonNode definition = remaining.definitions().get(crd);
            if (definition.path("metadata").hasNonNull("deletionTimestamp")) {
                // 被删除的是本次确认过的空业务定义。Operator 自身的 13 项定义必须一直保留。
                requireTerminating(definition, originalUids);
                pending = true;
                continue;
            }
            if (crd.endsWith(".operator.tekton.dev") && pendingChildren(remaining.instances(crd), originalUids)) {
                pending = true;
            }
        }
        return pending;
    }

    private static boolean pendingChildren(JsonNode items, Set<String> originalUids) {
        for (JsonNode child : items) {
            requireTerminating(child, originalUids);
        }
        return !items.isEmpty();
    }

    private static void requireTerminating(JsonNode item, Set<String> originalUids) {
        if (!originalUids.contains(item.at("/metadata/uid").asString(""))
                || !item.path("metadata").hasNonNull("deletionTimestamp")) {
            throw busy(item.path("kind").asString(), item);
        }
    }

    /** 命名空间只允许独立存在，或由当前根配置按默认方式管理。不能随任一子组件一起回收。 */
    static String namespaceUid(UninstallResources resources, Map<String, JsonNode> managed) {
        String uid = null;
        for (JsonNode item : resources.list("v1", "Namespace", "namespaces")) {
            if (!TARGET.equals(name(item))) {
                rejectCascade(item, managed);
                continue;
            }
            // 孤立删除后同一命名空间必须存活并解除属主，不能被同名新建掩盖。
            if (uid != null || item.path("metadata").hasNonNull("deletionTimestamp")) {
                throw invalid("Namespace");
            }
            checkNamespaceOwner(item, managed);
            uid = resources.observe(item);
        }
        if (uid == null) {
            throw invalid("Namespace " + TARGET);
        }
        return uid;
    }

    private static void checkNamespaceOwner(JsonNode item, Map<String, JsonNode> managed) {
        if (item.at("/metadata/ownerReferences").isEmpty()) {
            return;
        }
        JsonNode owner = controller(item, managed);
        if (!"TektonConfig".equals(owner.path("kind").asString()) || !"config".equals(name(owner))
                || !"true".equals(item.at("/metadata/labels/operator.tekton.dev~1targetNamespace").asString(""))) {
            throw busy("Namespace", item);
        }
    }

    /** 业务定义在整个集群内确认无用户后，仍需排除另一个发布或其他控制器管理的 CRD。 */
    static void checkDefinitions(UninstallResources resources, Map<String, JsonNode> managed) {
        for (JsonNode crd : resources.definitions().values()) {
            if (!name(crd).endsWith(".tekton.dev")) {
                rejectCascade(crd, managed);
                continue;
            }
            if (name(crd).endsWith(".operator.tekton.dev")) {
                // 受管的 13 项模板定义已在 Helm 清单中验证独立保留。扩展定义也不能挂到待删的属主。
                rejectCascade(crd, managed);
                continue;
            }
            checkDefinitionOwner(crd, managed);
            resources.observe(crd);
        }
    }

    private static void checkDefinitionOwner(JsonNode crd, Map<String, JsonNode> managed) {
        JsonNode meta = crd.path("metadata");
        if (meta.path("annotations").has("meta.helm.sh/release-name")
                || "Helm".equals(meta.at("/labels/app.kubernetes.io~1managed-by").asString(""))) {
            throw busy("CustomResourceDefinition", crd);
        }
        if (meta.path("ownerReferences").isEmpty()) {
            return;
        }
        // InstallerSet 的业务 CRD 使用子组件作属主。未知组或任意 InstallerSet 不能借用该例外。
        JsonNode owner = controller(crd, managed);
        String expected = switch (crd.at("/spec/group").asString("")) {
            case "tekton.dev", "resolution.tekton.dev" -> "TektonPipeline";
            case "triggers.tekton.dev" -> "TektonTrigger";
            case "dashboard.tekton.dev" -> "TektonDashboard";
            default -> throw invalid("CustomResourceDefinition");
        };
        if (!expected.equals(owner.path("kind").asString())) {
            throw busy("CustomResourceDefinition", crd);
        }
    }

    /** 固定版本的五个核心拦截器由 Trigger 的 InstallerSet 安装，同名自定义服务或地址不能随之删除。 */
    static void checkInterceptors(UninstallResources resources, Map<String, JsonNode> managed) {
        if (!resources.definitions().containsKey(INTERCEPTORS)) {
            return;
        }
        for (JsonNode item : resources.instances(INTERCEPTORS)) {
            JsonNode client = item.at("/spec/clientConfig");
            JsonNode service = client.path("service");
            if (!BUILT_IN.contains(name(item)) || !"ClusterInterceptor".equals(item.path("kind").asString(""))
                    || client.hasNonNull("url") || !TARGET.equals(service.path("namespace").asString(""))
                    || !"tekton-triggers-core-interceptors".equals(service.path("name").asString(""))
                    || service.path("port").asInt(-1) != 8443 || !name(item).equals(service.path("path").asString(""))) {
                throw busy("ClusterInterceptor", item);
            }
            // 反查两级 UID，禁止只靠内置名称把业务拦截器当成平台配置。
            JsonNode installer = controller(item, managed);
            if (!"TektonInstallerSet".equals(installer.path("kind").asString())
                    || !"TektonTrigger".equals(controller(installer, managed).path("kind").asString())) {
                throw busy("ClusterInterceptor", item);
            }
            resources.observe(item);
        }
    }

    /** 先收齐本轮所有 Operator 资源，再按唯一控制器引用核验父对象。 */
    static JsonNode controller(JsonNode item, Map<String, JsonNode> managed) {
        JsonNode refs = item.at("/metadata/ownerReferences");
        if (!refs.isArray() || refs.size() != 1) {
            throw busy(item.path("kind").asString(), item);
        }
        JsonNode ref = refs.get(0);
        JsonNode owner = managed.get(ref.path("uid").asString(""));
        if (owner == null || !ref.path("controller").asBoolean(false)
                || !VERSION.equals(ref.path("apiVersion").asString(""))
                || !owner.path("kind").equals(ref.path("kind")) || !owner.path("apiVersion").equals(ref.path("apiVersion"))
                || !name(owner).equals(ref.path("name").asString(""))) {
            throw busy(item.path("kind").asString(), item);
        }
        return owner;
    }

    private static void rejectCascade(JsonNode item, Map<String, JsonNode> managed) {
        JsonNode refs = item.at("/metadata/ownerReferences");
        if (refs.isArray() && refs.values().stream().anyMatch(r -> managed.containsKey(r.path("uid").asString("")))) {
            throw busy(item.path("kind").asString(), item);
        }
    }
}

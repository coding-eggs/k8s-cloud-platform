package com.coding.k8sserver.components.install;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.coding.k8sserver.components.install.UninstallResources.invalid;

/** 在卸载 Operator 前等待它处理自定义资源的终结器，不移除终结器、不重试失败的删除。 */
final class OperatorRemoval {
    private OperatorRemoval() {
    }

    /** 只清理已确认的对象。等待期间继续保护其他发布对象和所有业务使用者。 */
    static void remove(UninstallResources initial, List<UninstallObject> targets, Runnable authorize,
                       Consumer<UninstallResources> recheck) {
        Map<String, String> expected = new TreeMap<>(initial.versions());
        Set<UninstallObject> removed = new HashSet<>();
        try {
            for (UninstallObject object : targets) {
                // 每项都只允许使用本轮刚验证的对象。上一项等待期间撤权、换集群或升级发布都必须停止。
                authorize.run();
                JsonNode resource = initial.require(object.kind(), object.namespace(), object.name());
                deleteAndWait(initial.client(), object, resource);
                removed.add(object);
                expected.remove(object.path());
                // 一项清理可能等待终结器。此时新建的业务引用或被替换的对象须在下一项写入前发现。
                UninstallResources remaining = initial.afterRemoval(removed);
                recheck.accept(remaining);
                requireVersions(remaining, expected, object);
            }
        } catch (RuntimeException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    targets.getFirst().kind() + " 等配置清理或复核未完成，已停止卸载，请核对现场", failure);
        }
    }

    private static void requireVersions(UninstallResources remaining, Map<String, String> expected,
                                        UninstallObject removed) {
        if (!remaining.versions().equals(expected)) {
            throw invalid(removed.kind());
        }
    }

    private static void deleteAndWait(KubernetesClient client, UninstallObject object, JsonNode resource) {
        // 清理动作只涉及固定类型的控制器配置，绝不允许在此路径删除 CRD、命名空间、卷或 Secret。
        if (!Set.of("TektonConfig", "Instrumentation", "OpenTelemetryCollector", "ServiceMonitor",
                "Prometheus", "Alertmanager", "AlertmanagerConfig").contains(object.kind())) {
            throw invalid(object.kind());
        }
        JsonNode metadata = resource.path("metadata");
        // TektonConfig 的终结器会显式移除子组件。孤立其直接依赖以保护目标命名空间，禁止交给 GC 级联删除。
        String propagation = "TektonConfig".equals(object.kind()) ? "Orphan" : "Foreground";
        DeleteOptions options = new DeleteOptionsBuilder().withPropagationPolicy(propagation).withNewPreconditions()
                .withUid(metadata.path("uid").asString()).withResourceVersion(metadata.path("resourceVersion").asString())
                .endPreconditions().build();
        // 固定路径配合 UID 和资源版本，禁止根据请求体或标签批量删除。
        client.raw(object.path(), "DELETE", options);
        String api = object.version();
        int slash = api.indexOf('/');
        ResourceDefinitionContext type = new ResourceDefinitionContext.Builder()
                .withGroup(api.substring(0, slash)).withVersion(api.substring(slash + 1))
                .withKind(object.kind()).withPlural(object.plural()).withNamespaced(!object.namespace().isEmpty()).build();
        Resource<GenericKubernetesResource> current = object.namespace().isEmpty()
                ? client.genericKubernetesResources(type).withName(object.name())
                : client.genericKubernetesResources(type).inNamespace(object.namespace()).withName(object.name());
        // 仍在等待终结器时保留 Operator，超时由管理员核查，不能直接启动 Helm。
        if (current.get() != null) {
            current.waitUntilCondition(Objects::isNull, 90, TimeUnit.SECONDS);
        }
    }
}

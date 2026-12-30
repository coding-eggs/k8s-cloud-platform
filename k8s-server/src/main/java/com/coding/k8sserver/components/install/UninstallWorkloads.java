package com.coding.k8sserver.components.install;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static com.coding.k8sserver.components.install.UninstallResources.busy;
import static com.coding.k8sserver.components.install.UninstallResources.invalid;
import static com.coding.k8sserver.components.install.UninstallResources.namespace;

/** 卸载前同时检查在运行的 Pod 和尚未产生 Pod 的模板，覆盖零副本、暂停和定时任务。 */
final class UninstallWorkloads {
    /**
     * @param version 工作负载的 API 组和版本
     * @param kind 资源种类
     * @param plural 集群范围的列表路径末段
     * @param template Pod 模板位置，空路径表示资源本身就是 Pod
     */
    private record Source(String version, String kind, String plural, String template) {}

    /**
     * @param kind 工作负载类型
     * @param resource 包含所属命名空间及卷声明模板的原始资源
     * @param template 包含 Pod 元数据和规格的模板
     */
    record Workload(String kind, JsonNode resource, JsonNode template) {}

    private static final List<Source> SOURCES = List.of(
            // 先读取 Deployment 和 ReplicaSet，供网关逐级核实子资源 UID，不依赖各列表内部的顺序。
            new Source("apps/v1", "Deployment", "deployments", "/spec/template"),
            new Source("apps/v1", "ReplicaSet", "replicasets", "/spec/template"),
            new Source("v1", "Pod", "pods", ""),
            new Source("v1", "PodTemplate", "podtemplates", "/template"),
            new Source("v1", "ReplicationController", "replicationcontrollers", "/spec/template"),
            new Source("apps/v1", "DaemonSet", "daemonsets", "/spec/template"),
            new Source("apps/v1", "StatefulSet", "statefulsets", "/spec/template"),
            new Source("batch/v1", "Job", "jobs", "/spec/template"),
            new Source("batch/v1", "CronJob", "cronjobs", "/spec/jobTemplate/spec/template"));

    private UninstallWorkloads() {
    }

    /** 比对控制器的组、类型、名称和 UID，不能只凭标签或固定名称豁免工作负载。 */
    static boolean controlledBy(JsonNode item, String version, String kind, Map<String, String> owners) {
        JsonNode refs = item.at("/metadata/ownerReferences");
        if (!refs.isArray() || refs.size() != 1) {
            return false;
        }
        JsonNode ref = refs.get(0);
        String uid = ref.path("uid").asString("");
        return !uid.isBlank() && uid.equals(owners.get(ref.path("name").asString("")))
                && version.equals(ref.path("apiVersion").asString("")) && kind.equals(ref.path("kind").asString(""))
                && ref.path("controller").asBoolean(false);
    }

    static void check(UninstallResources resources, Predicate<Workload> dependsOnComponent) {
        for (Source source : SOURCES) {
            // 每类都跨命名空间读取，禁止只枚举当前租户或仅依赖 Pod 运行状态。
            JsonNode items = resources.list(source.version(), source.kind(), source.plural());
            for (JsonNode resource : items) {
                checkOne(source, resource, dependsOnComponent);
            }
        }
    }

    private static void checkOne(Source source, JsonNode resource, Predicate<Workload> dependsOnComponent) {
        JsonNode template = resource.at(source.template());
        if (namespace(resource).isBlank() || !template.path("spec").isObject()) {
            throw invalid(source.kind());
        }
        if (dependsOnComponent.test(new Workload(source.kind(), resource, template))) {
            throw busy(source.kind(), resource);
        }
    }
}

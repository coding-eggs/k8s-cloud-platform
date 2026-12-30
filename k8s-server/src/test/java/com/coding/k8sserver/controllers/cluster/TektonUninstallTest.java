package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.k8sserver.helm.HelmResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.coding.k8sserver.controllers.cluster.UninstallFixture.APPS;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.CRDS;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.metadata;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.object;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.path;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Tekton Operator 的 CRD 保留、配置清理顺序以及跨命名空间的存量使用者。 */
class TektonUninstallTest {
    private static final String NS = "tekton-operator";
    private static final String RELEASE = "platform-tekton-operator";
    private static final String GROUP = "operator.tekton.dev";
    private static final String VERSION = GROUP + "/v1alpha1";
    private static final String CONFIG = path(VERSION, "tektonconfigs/config");
    private static final String TARGET = "tekton-pipelines";
    private UninstallFixture f;
    private Map<String, Object> config;

    @BeforeEach
    void setup() throws IOException {
        f = new UninstallFixture("tekton", new ComponentUninstallTarget(NS, RELEASE, NS, "0.81.2"), NS);
        f.definition(GROUP, "v1alpha1", "TektonConfig", "tektonconfigs", false, true);
        f.definition(GROUP, "v1alpha1", "TektonPipeline", "tektonpipelines", false, true);
        f.definition(GROUP, "v1alpha1", "TektonInstallerSet", "tektoninstallersets", false, true);
        f.definition(GROUP, "v1alpha1", "TektonTrigger", "tektontriggers", false, true);
        f.definition(GROUP, "v1alpha1", "TektonDashboard", "tektondashboards", false, true);
        f.definition(GROUP, "v1alpha1", "TektonChain", "tektonchains", false, true);
        f.definition(GROUP, "v1alpha1", "TektonResult", "tektonresults", false, true);
        f.definition(GROUP, "v1alpha1", "ManualApprovalGate", "manualapprovalgates", false, true);
        f.definition(GROUP, "v1alpha1", "TektonPruner", "tektonpruners", false, true);
        f.definition(GROUP, "v1alpha1", "TektonScheduler", "tektonschedulers", false, true);
        f.definition(GROUP, "v1alpha1", "TektonMulticlusterProxyAAE", "tektonmulticlusterproxyaaes", false, true);
        f.definition(GROUP, "v1alpha1", "OpenShiftPipelinesAsCode", "openshiftpipelinesascodes", false, true);
        f.definition(GROUP, "v1alpha1", "SyncerService", "syncerservices", false, true);
        f.definition("tekton.dev", "v1", "Pipeline", "pipelines", true, false);
        f.definition("tekton.dev", "v1", "PipelineRun", "pipelineruns", true, false);
        f.definition("tekton.dev", "v1", "Task", "tasks", true, false);
        f.definition("tekton.dev", "v1", "TaskRun", "taskruns", true, false);
        f.list("v1", "Namespace", "namespaces", List.of(object("v1", "Namespace", null, TARGET, Map.of())));
        f.owned(APPS, "Deployment", "deployments", NS, NS, Map.of());
        f.owned(APPS, "Deployment", "deployments", NS, NS + "-webhook", Map.of());
        config = f.owned(VERSION, "TektonConfig", "tektonconfigs", null, "config",
                Map.of("spec", Map.of("profile", "all", "targetNamespace", TARGET)));
        f.list(VERSION, "TektonConfig", "tektonconfigs", List.of(config));
        f.publish();
    }

    @AfterEach
    void close() {
        f.close();
    }

    private void mockConfigDeletion() {
        f.api.write("DELETE", CONFIG, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
        f.api.afterWrite("DELETE", CONFIG, () -> {
            f.api.absent(CONFIG);
            f.list(VERSION, "TektonConfig", "tektonconfigs", List.of());
            f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of());
            f.list(VERSION, "TektonInstallerSet", "tektoninstallersets", List.of());
        });
    }

    private static Map<String, Object> child(String kind, String name, Map<String, Object> owner) {
        Map<String, Object> child = object(VERSION, kind, null, name, Map.of("spec", Map.of("targetNamespace", TARGET)));
        metadata(child).put("ownerReferences", List.of(Map.of("apiVersion", VERSION, "kind", owner.get("kind"),
                "name", metadata(owner).get("name"), "uid", metadata(owner).get("uid"), "controller", true)));
        return child;
    }

    /** 对照 v0.81.2 的默认属主关系。孤立删除只针对根配置，命名空间保留，空的业务 API 允许随终结器退出。 */
    @ParameterizedTest
    @ValueSource(strings = {"lite", "basic", "all"})
    void configCanKeepTheOperatorNamespaceEvenWhenItHasAnOwner(String profile) {
        Map<String, Object> target = operatorNamespace();
        config.put("spec", Map.of("profile", profile, "targetNamespace", TARGET));
        f.api.get(CONFIG, config);
        f.list(VERSION, "TektonConfig", "tektonconfigs", List.of(config));
        Map<String, Object> pipeline = child("TektonPipeline", "pipeline", config);
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of(pipeline));
        // Controller 安装的业务 API 由具体子组件持有，不由 Helm 直接删除。
        for (Map<String, Object> crd : f.definitions) {
            if (metadata(crd).get("name").toString().endsWith(".operator.tekton.dev")) {
                continue;
            }
            metadata(crd).put("ownerReferences", owner(pipeline));
        }
        if (!"lite".equals(profile)) {
            triggerDefaults("managed");
        }
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        mockConfigDeletion();
        f.api.afterAttempt("DELETE", CONFIG, () -> finalized(target));
        f.removesOnce();
        assertThat(f.api.written("DELETE", CONFIG)).contains("Orphan", "TektonConfig-config", "resourceVersion");
        assertThat(f.api.written("DELETE", "/api/v1/namespaces/" + TARGET)).isNull();
        assertThat(f.api.written("DELETE", CRDS + "/pipelines.tekton.dev")).isNull();
        assertThat(f.api.written("DELETE", CRDS + "/tektonconfigs.operator.tekton.dev")).isNull();
    }

    private void finalized(Map<String, Object> target) {
        // 模拟 GC 解开根配置的命名空间属主，子组件的终结器删除业务定义和标准拦截器。
        metadata(target).remove("ownerReferences");
        metadata(target).put("resourceVersion", "2");
        f.list("v1", "Namespace", "namespaces", List.of(target));
        f.list(VERSION, "TektonTrigger", "tektontriggers", List.of());
        f.definitions.removeIf(crd -> !metadata(crd).get("name").toString().endsWith(".operator.tekton.dev"));
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
    }

    private Map<String, Object> operatorNamespace() {
        Map<String, Object> target = object("v1", "Namespace", null, TARGET, Map.of());
        metadata(target).put("labels", Map.of("operator.tekton.dev/targetNamespace", "true"));
        metadata(target).put("ownerReferences", owner(config));
        f.list("v1", "Namespace", "namespaces", List.of(target));
        return target;
    }

    private static List<Map<String, Object>> owner(Map<String, Object> row) {
        return List.of(Map.of("kind", row.get("kind"), "name", metadata(row).get("name"), "apiVersion", VERSION,
                "uid", metadata(row).get("uid"), "controller", true));
    }

    /** 只有固定的五个核心拦截器可以连同所属的 Trigger 一起清理。 */
    private void triggerDefaults(String mode) {
        String group = "triggers.tekton.dev";
        String version = group + "/v1alpha1";
        Map<String, Object> trigger = child("TektonTrigger", "trigger", config);
        Map<String, Object> installer = child("TektonInstallerSet", "trigger-install", trigger);
        f.list(VERSION, "TektonTrigger", "tektontriggers", List.of(trigger));
        f.list(VERSION, "TektonInstallerSet", "tektoninstallersets", List.of(installer));
        f.definition(group, "v1alpha1", "ClusterInterceptor", "clusterinterceptors", false, false);
        metadata(f.definitions.getLast()).put("ownerReferences", owner(trigger));
        List<Map<String, Object>> defaults = new ArrayList<>();
        for (String name : List.of("cel", "bitbucket", "slack", "github", "gitlab")) {
            Map<String, Object> service = Map.of("name", "tekton-triggers-core-interceptors", "port", 8443,
                    "path", name, "namespace", "foreignTarget".equals(mode) ? "other" : TARGET);
            Map<String, Object> row = object(version, "ClusterInterceptor", null, name,
                    Map.of("spec", Map.of("clientConfig", Map.of("service", service))));
            metadata(row).put("ownerReferences", owner("foreignOwner".equals(mode) ? config : installer));
            defaults.add(row);
        }
        if ("extra".equals(mode)) {
            defaults.add(object(version, "ClusterInterceptor", null, "other", Map.of()));
        }
        f.list(version, "ClusterInterceptor", "clusterinterceptors", defaults);
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
    }

    @ParameterizedTest
    @ValueSource(strings = {"foreignTarget", "foreignOwner", "extra"})
    void customInterceptorsAlwaysBlock(String mode) {
        triggerDefaults(mode);
        f.blocked("ClusterInterceptor");
    }

    @ParameterizedTest
    @ValueSource(strings = {"foreignDefinition", "anotherHelmRelease", "foreignNamespace", "missingNamespace",
            "lostController", "extraSource"})
    void protectsDefinitionsAndNamespaceBoundariesDuringFinalization(String mode) {
        Map<String, Object> target = operatorNamespace();
        Map<String, Object> definition = f.definitions.getLast();
        switch (mode) {
            case "foreignDefinition" -> metadata(definition).put("ownerReferences", owner(
                    child("TektonPipeline", "foreign", config)));
            case "anotherHelmRelease" -> metadata(definition).put("annotations",
                    Map.of("meta.helm.sh/release-name", "external"));
            case "foreignNamespace" -> metadata(target).put("ownerReferences", owner(
                    child("TektonPipeline", "pipeline", config)));
            case "missingNamespace" -> f.list("v1", "Namespace", "namespaces", List.of());
            case "lostController" -> metadata(target).put("ownerReferences", List.of(Map.of(
                    "uid", metadata(config).get("uid"), "controller", false)));
            case "extraSource" -> {
                f.definition("other.io", "v1", "Item", "items", true, false);
                metadata(f.definitions.getLast()).put("ownerReferences", owner(config));
            }
            default -> throw new AssertionError(mode);
        }
        if (!"missingNamespace".equals(mode)) {
            f.list("v1", "Namespace", "namespaces", List.of(target));
        }
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.blocked("");
    }

    @ParameterizedTest
    @ValueSource(strings = {"replaced", "terminating", "missing", "attached"})
    void operatorStaysOnlineUnlessTheSameNamespaceSurvives(String mode) {
        Map<String, Object> target = operatorNamespace();
        mockConfigDeletion();
        f.api.afterAttempt("DELETE", CONFIG, () -> {
            if (!"attached".equals(mode)) {
                metadata(target).remove("ownerReferences");
            }
            if ("replaced".equals(mode)) {
                metadata(target).put("uid", "different");
            }
            if ("terminating".equals(mode)) {
                metadata(target).put("deletionTimestamp", "2026-01-01T00:00:00Z");
            }
            f.list("v1", "Namespace", "namespaces", "missing".equals(mode) ? List.of() : List.of(target));
        });
        f.confirm();
        assertThat(f.endpoint.apply(f.request).getData().isSuccess()).isFalse();
        assertThat(f.api.written("DELETE", CONFIG)).contains("Orphan");
        verifyNoInteractions(f.helm);
    }

    @Test
    void confirmedNamespaceCannotBeReplacedBeforeDeletingTheConfig() {
        Map<String, Object> target = operatorNamespace();
        f.changesBeforeHelm(() -> {
            metadata(target).put("uid", "replaced");
            f.list("v1", "Namespace", "namespaces", List.of(target));
        });
        assertThat(f.api.written("DELETE", CONFIG)).isNull();
        verifyNoInteractions(f.helm);
    }

    /** 根配置先消失时，允许仍在退出的原有子组件完成终结器，不能因此重放删除。 */
    @ParameterizedTest
    @ValueSource(strings = {"pipeline", "definition", "differentUid", "newTask"})
    void onlyWaitsForTheOriginalTerminatingChildren(String mode) {
        Map<String, Object> pipeline = child("TektonPipeline", "pipeline", config);
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of(pipeline));
        mockConfigDeletion();
        f.api.afterWrite("DELETE", CONFIG, () -> {
            f.api.absent(CONFIG);
            f.list(VERSION, "TektonConfig", "tektonconfigs", List.of());
            if ("definition".equals(mode)) {
                terminatingDefinition();
            } else {
                terminatingPipeline(pipeline, mode);
            }
        });
        if ("pipeline".equals(mode) || "definition".equals(mode)) {
            f.removesOnce();
        } else {
            f.confirm();
            assertThat(f.endpoint.apply(f.request).getData().isSuccess()).isFalse();
            verifyNoInteractions(f.helm);
        }
        assertThat(f.api.written("DELETE", CONFIG)).contains("Orphan");
        assertThat(f.api.written("DELETE", path(VERSION, "tektonpipelines/pipeline"))).isNull();
    }

    private void terminatingDefinition() {
        // 子组件已删除，业务定义尚在等待 CRD 终结器，不能把仍在运行的子组件当成已退出。
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of());
        metadata(f.definitions.getLast()).put("deletionTimestamp", "2026-01-01T00:00:00Z");
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.api.afterAttempt("GET", CRDS, () -> {
            f.definitions.removeLast();
            f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        });
    }

    private void terminatingPipeline(Map<String, Object> pipeline, String mode) {
        metadata(pipeline).put("deletionTimestamp", "2026-01-01T00:00:00Z");
        if ("differentUid".equals(mode)) {
            metadata(pipeline).put("uid", "new");
        }
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of(pipeline));
        f.api.afterAttempt("GET", path(VERSION, "tektonpipelines"), () -> {
            f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of());
            if ("newTask".equals(mode)) {
                f.list("tekton.dev/v1", "Task", "tasks",
                        List.of(object("tekton.dev/v1", "Task", "other", "late", Map.of())));
            }
        });
    }

    /** 真实归属链可以跨两代，列表顺序不保证先出现父对象。预检只读，删除必须带资源版本。 */
    @ParameterizedTest
    @ValueSource(strings = {"lite", "basic", "all"})
    void operatorFinishesManagedChildrenBeforeItsOwnRemoval(String profile) {
        config.put("spec", Map.of("profile", profile, "targetNamespace", TARGET));
        f.api.get(CONFIG, config);
        f.list(VERSION, "TektonConfig", "tektonconfigs", List.of(config));
        Map<String, Object> pipeline = child("TektonPipeline", "pipeline", config);
        Map<String, Object> installer = child("TektonInstallerSet", "installer", pipeline);
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of(pipeline));
        f.list(VERSION, "TektonInstallerSet", "tektoninstallersets", List.of(installer));
        mockConfigDeletion();
        f.confirm();
        assertThat(f.api.written("DELETE", CONFIG)).isNull();
        when(f.helm.uninstall(anyString(), anyString(), anyString())).thenAnswer(call -> {
            assertThat(f.api.written("DELETE", CONFIG)).contains("resourceVersion", "\"1\"");
            return new HelmResult(true, 0, "done");
        });
        assertThat(f.endpoint.apply(f.request).getData().isSuccess()).isTrue();
        assertThat(f.api.written("DELETE", CONFIG)).isNotBlank();
        assertThat(f.api.written("DELETE", CRDS + "/tektonconfigs.operator.tekton.dev")).isNull();
    }

    @ParameterizedTest
    @CsvSource({"tekton.dev,v1,Pipeline,pipelines", "tekton.dev,v1,PipelineRun,pipelineruns",
            "tekton.dev,v1,Task,tasks", "tekton.dev,v1,TaskRun,taskruns",
            "triggers.tekton.dev,v1beta1,EventListener,eventlisteners",
            "triggers.tekton.dev,v1beta1,TriggerTemplate,triggertemplates",
            "tekton.dev,v1beta1,CustomRun,customruns", "resolution.tekton.dev,v1beta1,ResolutionRequest,resolutionrequests"})
    void allServedTektonKindsBlockEvenOutsideTheOperatorNamespace(String group, String version,
                                                                 String kind, String plural) {
        if (!"tekton.dev".equals(group) || "CustomRun".equals(kind)) {
            f.definition(group, version, kind, plural, true, false);
        }
        String api = group + "/" + version;
        f.list(api, kind, plural, List.of(object(api, kind, "another-tenant", "still-used", Map.of())));
        f.blocked("another-tenant/still-used");
        assertThat(f.api.written("DELETE", CONFIG)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"anotherConfig", "foreignOwner", "noOwner", "badNamespace", "missingKeep", "missingCrd",
            "forbidden", "pending", "missingKind", "partial", "cascade", "namespaceCascade", "ownerCycle"})
    void rejectsUnmanagedOperatorsAndIncompleteProtection(String problem) {
        Map<String, Object> pipeline = child("TektonPipeline", "pipeline", config);
        switch (problem) {
            case "anotherConfig" -> f.list(VERSION, "TektonConfig", "tektonconfigs", List.of(config,
                    object(VERSION, "TektonConfig", null, "other", Map.of())));
            case "foreignOwner" -> metadata(pipeline).put("ownerReferences", List.of(Map.of("apiVersion", VERSION,
                    "kind", "TektonConfig", "name", "config", "uid", "foreign", "controller", true)));
            case "noOwner" -> metadata(pipeline).remove("ownerReferences");
            case "badNamespace" -> config.put("spec", Map.of("profile", "all", "targetNamespace", "tenant"));
            case "missingKeep" -> metadata(f.manifest.getFirst()).remove("annotations");
            case "missingCrd" -> f.definitions.removeFirst();
            case "forbidden" -> f.api.forbid(path("tekton.dev/v1", "tasks"));
            case "pending" -> f.labels.put("status", "pending-upgrade");
            case "missingKind" -> f.definitions.removeLast();
            case "partial" -> f.api.get(path("tekton.dev/v1", "pipelineruns"),
                    Map.of("apiVersion", "tekton.dev/v1", "kind", "PipelineRunList",
                            "metadata", Map.of("remainingItemCount", 1), "items", List.of()));
            case "cascade" -> metadata(f.definitions.getFirst()).put("ownerReferences",
                    metadata(pipeline).get("ownerReferences"));
            case "namespaceCascade" -> {
                Map<String, Object> ns = object("v1", "Namespace", null, TARGET, Map.of());
                metadata(ns).put("ownerReferences", metadata(pipeline).get("ownerReferences"));
                f.list("v1", "Namespace", "namespaces", List.of(ns));
            }
            case "ownerCycle" -> pipeline = child("TektonPipeline", "pipeline", pipeline);
            default -> throw new AssertionError(problem);
        }
        f.api.get(CONFIG, config);
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of(pipeline));
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.publish();
        f.blocked("missingKeep".equals(problem) ? "升级" : "");
        assertThat(f.api.written("DELETE", CONFIG)).isNull();
    }

    /** Kubernetes 的强类型列表可省略每个对象的组和类型，仍须逐项核对控制器 UID。 */
    @Test
    void typedListsCanOmitPerItemTypeMetadata() {
        Map<String, Object> child = child("TektonPipeline", "pipeline", config);
        child.remove("kind");
        child.remove("apiVersion");
        config.remove("kind");
        config.remove("apiVersion");
        f.list(VERSION, "TektonConfig", "tektonconfigs", List.of(config));
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of(child));
        for (Map<String, Object> definition : f.definitions) {
            definition.remove("kind");
            definition.remove("apiVersion");
        }
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        mockConfigDeletion();
        f.removesOnce();
    }

    /** 控制器派生资源的属主、权限和业务定义都要与本次确认的对象一致。 */
    @ParameterizedTest
    @ValueSource(strings = {"foreignSecret", "foreignRole", "ownedPipelineApi", "namespaceOwner",
            "badReference", "malformedOwner", "nestedDefinition", "secondController", "missingDependency"})
    void onlyManagedChildrenWithIndependentDefinitionsCanBeRemoved(String change) {
        Map<String, Object> pipeline = child("TektonPipeline", "pipeline", config);
        Map<String, Object> reference = Map.of("uid", metadata(pipeline).get("uid"), "kind", "TektonPipeline");
        switch (change) {
            case "foreignSecret" -> f.owned("v1", "Secret", "secrets", NS, NS + "-user", Map.of());
            case "foreignRole" -> f.owned("rbac.authorization.k8s.io/v1", "Role", "roles", NS, NS + "-access", Map.of());
            case "ownedPipelineApi" -> metadata(f.definitions.getLast()).put("ownerReferences", List.of(reference));
            case "namespaceOwner" -> {
                Map<String, Object> namespace = object("v1", "Namespace", null, "another", Map.of());
                metadata(namespace).put("ownerReferences", List.of(reference));
                f.list("v1", "Namespace", "namespaces", List.of(namespace));
            }
            case "badReference" -> metadata(pipeline).put("ownerReferences", List.of(
                    Map.of("kind", "TektonConfig", "name", "config", "apiVersion", VERSION, "controller", false,
                            "uid", metadata(config).get("uid"))));
            case "malformedOwner" -> metadata(f.definitions.getLast()).put("ownerReferences", Map.of());
            case "nestedDefinition" -> {
                // 属主位于发布清单之外时也不能连带删掉 API 定义。
                Map<String, Object> installer = child("TektonInstallerSet", "holder", pipeline);
                f.list(VERSION, "TektonInstallerSet", "tektoninstallersets", List.of(installer));
                metadata(f.definitions.getLast()).put("ownerReferences",
                        List.of(Map.of("uid", metadata(installer).get("uid"))));
            }
            case "secondController" -> metadata(pipeline).put("ownerReferences", List.of(reference, reference));
            case "missingDependency" -> f.definitions.removeLast();
            default -> throw new AssertionError(change);
        }
        f.list(VERSION, "TektonPipeline", "tektonpipelines", List.of(pipeline));
        f.list(UninstallFixture.CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.publish();
        f.blocked("");
        assertThat(f.api.written("DELETE", CONFIG)).isNull();
    }

    @Test
    void aRunAppearingAfterTheBatchCheckPreventsAllWrites() {
        mockConfigDeletion();
        f.changesBeforeHelm(() -> f.list("tekton.dev/v1", "PipelineRun", "pipelineruns", List.of(
                object("tekton.dev/v1", "PipelineRun", "tenant", "late", Map.of()))));
        assertThat(f.api.written("DELETE", CONFIG)).isNull();
    }

    @Test
    void configConflictMustLeaveTheOperatorRunning() {
        f.confirm();
        f.api.write("DELETE", CONFIG, 409, Map.of("message", "private-conflict"));
        ComponentInstallResultDTO result = f.endpoint.apply(f.request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("TektonConfig").doesNotContain("private-");
        verifyNoInteractions(f.helm);
    }

    @Test
    void rechecksConsumersAfterTheOperatorHasFinalizedTheConfig() {
        mockConfigDeletion();
        f.api.afterAttempt("DELETE", CONFIG, () -> f.list("tekton.dev/v1", "Task", "tasks",
                List.of(object("tekton.dev/v1", "Task", "tenant", "late", Map.of()))));
        f.confirm();
        ComponentInstallResultDTO result = f.endpoint.apply(f.request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("TektonConfig");
        verifyNoInteractions(f.helm);
    }
}

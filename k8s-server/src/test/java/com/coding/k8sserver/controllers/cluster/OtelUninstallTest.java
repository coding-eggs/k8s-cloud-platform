package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.k8sserver.components.OtelServiceMonitorObjects;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.coding.k8sserver.controllers.cluster.UninstallFixture.APPS;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.CRD;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.CRDS;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.metadata;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.object;
import static com.coding.k8sserver.controllers.cluster.UninstallFixture.path;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

/** 业务集群 OTel 卸载要保护所有租户、尚未生成 Pod 的模板、平台保留的 CRD 和凭据。 */
class OtelUninstallTest {
    private static final String NS = "opentelemetry-operator-system";
    private static final String NAME = "platform-otel-operator-opentelemetry-operator";
    private static final String GROUP = "opentelemetry.io";
    private static final String ALPHA = GROUP + "/v1alpha1";
    private static final String BETA = GROUP + "/v1beta1";
    private static final String MONITOR = "monitoring.coreos.com/v1";
    private static final String INST = "instrumentations";
    private static final String COL = "opentelemetrycollectors";
    private static final String MON = "monitor";
    private static final String GATEWAY = "platform-otel-gateway";
    private static final String FIRST = path(ALPHA, "namespaces/monitor/instrumentations/platform-instrumentation");
    private static final String SERVICE_MONITOR = path(MONITOR, "namespaces/monitor/servicemonitors/" + GATEWAY);
    private final List<Map<String, Object>> instruments = new ArrayList<>();
    private final List<Map<String, Object>> collectors = new ArrayList<>();
    private UninstallFixture f;

    @BeforeEach
    void setup() throws IOException {
        f = new UninstallFixture("otel-operator", new ComponentUninstallTarget(NS, "platform-otel-operator",
                "otel-operator", "0.126.0"), "opentelemetry-operator");
        f.definition(GROUP, "v1alpha1", "Instrumentation", INST, true, true);
        f.definition(GROUP, "v1beta1", "OpenTelemetryCollector", COL, true, true);
        f.definition(GROUP, "v1alpha1", "OpAMPBridge", "opampbridges", true, true);
        f.definition(GROUP, "v1alpha1", "TargetAllocator", "targetallocators", true, true);
        f.owned(APPS, "Deployment", "deployments", NS, NAME, Map.of());
        for (String suffix : List.of("", "-logs", "-all")) {
            instruments.add(f.owned(ALPHA, "Instrumentation", INST, MON, "platform-instrumentation" + suffix, Map.of()));
        }
        collectors.add(f.owned(BETA, "OpenTelemetryCollector", COL, MON, GATEWAY,
                Map.of("spec", Map.of("mode", "deployment"))));
        collectors.add(f.owned(BETA, "OpenTelemetryCollector", COL, MON, "platform-otel-sidecar",
                Map.of("spec", Map.of("mode", "sidecar"))));
        f.list(ALPHA, "Instrumentation", INST, instruments);
        f.list(BETA, "OpenTelemetryCollector", COL, collectors);
        instruments.forEach(item -> f.deletion(ALPHA, "Instrumentation", INST, instruments, item));
        collectors.forEach(item -> f.deletion(BETA, "OpenTelemetryCollector", COL, collectors, item));
        f.list("v1", "Namespace", "namespaces", List.of());
        f.list("v1", "ConfigMap", "configmaps", List.of());
        f.noWorkloads();
        f.publish();
    }

    @AfterEach
    void close() {
        f.close();
    }

    /** 网关使用同名 ServiceAccount。只有完整控制器链可豁免自身，不能只靠 Pod 名称或标签。 */
    @ParameterizedTest
    @ValueSource(strings = {"managed", "wrongRoot", "wrongDeployment", "wrongSet", "notController", "otherNamespace",
            "inject"})
    void gatewayWorkloadsMustTraceBackToThisCollector(String change) {
        String service = OtelServiceMonitorObjects.SERVICE_NAME;
        Map<String, Object> template = Map.of("spec", Map.of("serviceAccountName", service));
        Map<String, Object> deployment = object(APPS, "Deployment", MON, service,
                Map.of("spec", Map.of("template", template)));
        Map<String, Object> replica = object(APPS, "ReplicaSet", MON, service + "-rs",
                Map.of("spec", Map.of("template", template)));
        Map<String, Object> pod = object("v1", "Pod", "otherNamespace".equals(change) ? "tenant" : MON,
                service + "-rs-pod", template);
        metadata(deployment).put("ownerReferences", owner(collectors.getFirst(), "wrongRoot".equals(change), true));
        metadata(replica).put("ownerReferences", owner(deployment, "wrongDeployment".equals(change), true));
        metadata(pod).put("ownerReferences", owner(replica, "wrongSet".equals(change), !"notController".equals(change)));
        if ("inject".equals(change)) {
            metadata(pod).put("annotations", Map.of("sidecar.opentelemetry.io/inject", "true"));
        }
        f.list(APPS, "Deployment", "deployments", List.of(deployment));
        f.list(APPS, "ReplicaSet", "replicasets", List.of(replica));
        f.list("v1", "Pod", "pods", List.of(pod));
        if ("managed".equals(change)) {
            f.removesOnce();
        } else {
            f.blocked("");
        }
    }

    private static List<Map<String, Object>> owner(Map<String, Object> parent, boolean replaced, boolean controller) {
        return List.of(Map.of("apiVersion", parent.get("apiVersion"), "kind", parent.get("kind"),
                "name", metadata(parent).get("name"), "controller", controller,
                "uid", replaced ? "foreign" : metadata(parent).get("uid")));
    }

    @Test
    void dnsReferencesRemainConsumersRegardlessOfCase() {
        f.list("v1", "ConfigMap", "configmaps", List.of(object("v1", "ConfigMap", MON, "exporter",
                Map.of("data", Map.of("url", "http://PLATFORM-OTEL-GATEWAY-COLLECTOR.monitor:4317")))));
        f.blocked("monitor/exporter");
    }

    /** 关闭的注入和未使用的 Istio provider 声明不等同于实际开启追踪。 */
    @Test
    void deletesOnlyTheFiveOwnedResourcesBeforeHelmAndRetainsAllDefinitionsAndCredentials() {
        f.workload(APPS, "Deployment", "deployments", template("sidecar.opentelemetry.io/inject", "false"));
        Map<String, Object> mesh = object("v1", "ConfigMap", "istio-system", "istio", Map.of("data", Map.of(
                "mesh", "extensionProviders:\n- name: platform-otel\n  opentelemetry:\n"
                        + "    service: platform-otel-gateway-collector.monitor.svc.cluster.local\n    port: 4317")));
        f.list("v1", "ConfigMap", "configmaps", List.of(mesh));
        f.confirm();
        assertThat(f.api.written("DELETE", FIRST)).isNull();
        f.request.getReleases().getFirst().setValues(Map.of());
        f.removesOnce();
        assertThat(f.api.written("DELETE", FIRST)).contains("Instrumentation-platform-instrumentation",
                "resourceVersion", "Foreground");
        assertThat(instruments).isEmpty();
        assertThat(collectors).isEmpty();
        for (Map<String, Object> definition : f.definitions) {
            assertThat(f.api.written("DELETE", CRDS + "/" + metadata(definition).get("name"))).isNull();
        }
        assertThat(f.api.written("DELETE", "/api/v1/namespaces/monitor/secrets/platform-otel-es")).isNull();
        assertThat(f.api.written("DELETE", "/api/v1/namespaces/monitor")).isNull();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"MANAGEMENT", "unknown", ""})
    void refusesManagementOrUnverifiedRolesEvenOnDirectExecutionRequests(String role) {
        f.cluster.setClusterRole(role);
        f.blocked("业务集群");
    }

    /** 线上补上 keep 不能保护 Helm 保存的旧发布，反过来也不能放过已失去保护的现场。 */
    @ParameterizedTest
    @ValueSource(strings = {"stored", "live", "owner", "missing", "otherNamespace", "mode", "replacement",
            "missingCollector", "foreignObject", "incomplete", "forbidden", "bootstrap"})
    void rejectsUnsafeOrPartialReleases(String change) {
        switch (change) {
            case "stored" -> metadata(f.manifest.getFirst()).remove("annotations");
            case "live" -> metadata(f.definitions.getFirst()).put("annotations", Map.of());
            case "owner" -> metadata(f.definitions.getFirst()).put("ownerReferences", List.of(Map.of("uid", "foreign")));
            case "missing" -> f.definitions.removeLast();
            case "otherNamespace" -> metadata(f.manifest.getLast()).put("namespace", "tenant");
            case "mode" -> {
                collectors.getFirst().put("spec", Map.of("mode", "statefulset"));
                f.api.get(path(BETA, "namespaces/monitor/" + COL + "/" + GATEWAY), collectors.getFirst());
            }
            case "replacement" -> metadata(collectors.getFirst()).put("uid", "other");
            case "missingCollector" -> collectors.removeLast();
            case "foreignObject" -> f.owned(ALPHA, "Instrumentation", INST, MON, "foreign", Map.of());
            case "incomplete" -> f.api.get(path(ALPHA, "targetallocators"), Map.of("kind", "TargetAllocatorList",
                    "apiVersion", ALPHA, "metadata", Map.of("continue", "next"), "items", List.of()));
            case "forbidden" -> f.api.forbid(path(ALPHA, INST));
            case "bootstrap" -> f.manifest.removeIf(o -> o.get("apiVersion").toString().startsWith(GROUP + "/"));
            default -> throw new AssertionError(change);
        }
        f.list(CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.list(BETA, "OpenTelemetryCollector", COL, collectors);
        f.publish();
        f.blocked("stored".equals(change) ? "升级" : "");
        assertThat(f.api.written("DELETE", FIRST)).isNull();
    }

    @ParameterizedTest
    @CsvSource({"v1alpha1,Instrumentation,instrumentations", "v1beta1,OpenTelemetryCollector,opentelemetrycollectors",
            "v1alpha1,OpAMPBridge,opampbridges", "v1alpha1,TargetAllocator,targetallocators",
            "v1,ExtraCollector,extracollectors"})
    void checksEveryRegisteredOtelTypeInAllNamespaces(String version, String kind, String plural) {
        if ("v1".equals(version)) {
            f.definition(GROUP, version, kind, plural, true, false);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        if (INST.equals(plural)) {
            rows.addAll(instruments);
        }
        if (COL.equals(plural)) {
            rows.addAll(collectors);
        }
        rows.add(object(GROUP + "/" + version, kind, "another", GATEWAY, Map.of()));
        f.list(GROUP + "/" + version, kind, plural, rows);
        f.blocked("another/" + GATEWAY);
    }

    private static Map<String, Object> template(String key, String value) {
        return Map.of("metadata", Map.of("annotations", Map.of(key, value)), "spec", Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"instrumentation.opentelemetry.io/inject-java", "instrumentation.opentelemetry.io/inject-sdk",
            "sidecar.opentelemetry.io/inject", "platform.coding/otel-log-file"})
    void suspendedTemplatesStillUseTheOperator(String key) {
        f.workload("batch/v1", "CronJob", "cronjobs", template(key, "monitor/platform-instrumentation"));
        f.blocked("tenant-b/consumer");
    }

    @Test
    void namespaceInjectionAloneIsSufficientToBlock() {
        Map<String, Object> tenant = object("v1", "Namespace", null, "tenant-b", Map.of());
        metadata(tenant).put("annotations", Map.of("instrumentation.opentelemetry.io/inject-python", "true"));
        f.list("v1", "Namespace", "namespaces", List.of(tenant));
        f.blocked("tenant-b");
    }

    @Test
    void directOtlpExportersAreConsumersEvenWithoutInjection() {
        f.workload("v1", "Pod", "pods", Map.of("spec", Map.of("containers", List.of(Map.of("env", List.of(
                Map.of("name", "OTEL_EXPORTER_OTLP_ENDPOINT",
                        "value", "http://platform-otel-gateway-collector.monitor.svc:4317")))))));
        f.blocked("tenant-b/consumer");
    }

    @Test
    void protectsOtherConfigMapsEvenIfTheyContainOnlyTheServiceName() {
        f.list("v1", "ConfigMap", "configmaps", List.of(object("v1", "ConfigMap", "tenant-b", "exporter",
                Map.of("data", Map.of("url", "https://private-token@platform-otel-gateway-collector.monitor:4318")))));
        f.blocked("tenant-b/exporter");
    }

    @Test
    void checksEveryTracingProvider() {
        f.definition("telemetry.istio.io", "v1", "Telemetry", "telemetries", true, false);
        f.list("telemetry.istio.io/v1", "Telemetry", "telemetries", List.of(object("telemetry.istio.io/v1",
                "Telemetry", "other", "waypoint", Map.of("spec", Map.of("tracing", List.of(
                        Map.of("providers", List.of(Map.of("name", "other"))),
                        Map.of("providers", List.of(Map.of("name", "platform-otel")))))))));
        f.blocked("other/waypoint");
    }

    /** 后置采集规则未进入 Helm 清单，必须单独比对平台生成的规则和归属。 */
    @ParameterizedTest
    @ValueSource(strings = {"managed", "foreign", "modified", "other"})
    void protectsUnownedMonitorsAndRemovesOnlyThePlatformRule(String mode) {
        f.definition("monitoring.coreos.com", "v1", "ServiceMonitor", "servicemonitors", true, false);
        Map<String, Object> rule = object(MONITOR, "ServiceMonitor", MON, "other".equals(mode) ? "other" : GATEWAY,
                OtelServiceMonitorObjects.build(MON).getAdditionalProperties());
        if (!"foreign".equals(mode)) {
            metadata(rule).put("labels", OtelServiceMonitorObjects.build(MON).getMetadata().getLabels());
        }
        if ("modified".equals(mode)) {
            rule.put("spec", Map.of("selector", Map.of()));
        }
        List<Map<String, Object>> rules = new ArrayList<>(List.of(rule));
        f.list(MONITOR, "ServiceMonitor", "servicemonitors", rules);
        if ("managed".equals(mode)) {
            f.deletion(MONITOR, "ServiceMonitor", "servicemonitors", rules, rule);
            f.removesOnce();
            assertThat(f.api.written("DELETE", SERVICE_MONITOR)).contains("ServiceMonitor-" + GATEWAY);
            return;
        }
        f.blocked("ServiceMonitor");
        assertThat(f.api.written("DELETE", SERVICE_MONITOR)).isNull();
    }

    @Test
    void lastRoleCheckCanStillCancelWithoutWriting() {
        f.changesBeforeHelm(() -> f.cluster.setClusterRole("MANAGEMENT"));
        assertThat(f.api.written("DELETE", FIRST)).isNull();
    }

    /** 后置权限复查和等待前一个资源删除期间新增的使用者也必须阻断下一次写入。 */
    @Test
    void namespaceInjectionAppearingDuringCleanupStopsAtTheNextWrite() {
        f.api.afterAttempt("DELETE", FIRST, () -> {
            Map<String, Object> tenant = object("v1", "Namespace", null, "tenant", Map.of());
            metadata(tenant).put("annotations", Map.of("sidecar.opentelemetry.io/inject", "true"));
            f.list("v1", "Namespace", "namespaces", List.of(tenant));
        });
        f.confirm();
        ComponentInstallResultDTO result = f.endpoint.apply(f.request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(instruments).hasSize(2);
        assertThat(collectors).hasSize(2);
        verifyNoInteractions(f.helm);
    }

    @Test
    void malformedInjectionAnnotationsCannotBeTreatedAsDisabled() {
        Map<String, Object> tenant = object("v1", "Namespace", null, "tenant", Map.of());
        metadata(tenant).put("annotations", List.of());
        f.list("v1", "Namespace", "namespaces", List.of(tenant));
        f.blocked("");
    }

    @Test
    void meshDefaultProviderAndAdditionalGatewayReferencesAreStillUsage() {
        Map<String, Object> mesh = object("v1", "ConfigMap", "istio-system", "istio", Map.of("data", Map.of(
                "mesh", "extensionProviders:\n- name: platform-otel\n  opentelemetry:\n"
                        + "    service: platform-otel-gateway-collector.monitor.svc.cluster.local\n    port: 4317\n"
                        + "- name: other\n  opentelemetry:\n    service: platform-otel-gateway-collector.monitor\n")));
        f.list("v1", "ConfigMap", "configmaps", List.of(mesh));
        f.blocked("ConfigMap");
    }

    @Test
    void lateConsumersAreCheckedBeforeStartingAnyCleanup() {
        f.changesBeforeHelm(() -> f.workload(APPS, "Deployment", "deployments",
                template("sidecar.opentelemetry.io/inject", "true")));
        assertThat(f.api.written("DELETE", FIRST)).isNull();
    }

    @Test
    void roleChangeDuringCleanupPreventsAnyFurtherWrites() {
        f.api.afterAttempt("DELETE", FIRST, () -> f.cluster.setClusterRole("MANAGEMENT"));
        f.confirm();
        ComponentInstallResultDTO result = f.endpoint.apply(f.request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("核对现场");
        assertThat(instruments).hasSize(2);
        verifyNoInteractions(f.helm);
    }

    @Test
    void aPreconditionFailureNeverForcesDeletionOrUninstallsTheController() {
        f.api.write("DELETE", FIRST, 409, Map.of("message", "private-conflict"));
        f.confirm();
        ComponentInstallResultDTO result = f.endpoint.apply(f.request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("核对现场").doesNotContain("private-");
        assertThat(instruments).hasSize(3);
        verifyNoInteractions(f.helm);
    }

    @Test
    void doesNotIgnoreNewCollectorsDuringCleanup() {
        f.api.afterAttempt("DELETE", FIRST, () -> collectors.add(
                object(BETA, "OpenTelemetryCollector", "tenant-b", "new", Map.of())));
        f.confirm();
        ComponentInstallResultDTO result = f.endpoint.apply(f.request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("核对现场");
        verifyNoInteractions(f.helm);
    }
}

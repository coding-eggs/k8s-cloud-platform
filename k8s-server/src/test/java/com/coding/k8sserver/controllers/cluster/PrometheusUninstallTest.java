package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.k8sserver.components.PlatformAlertingObjects;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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

/** 受管监控栈的默认规则、单个远程写入、后置告警回调与持久卷均有独立的保护条件。 */
class PrometheusUninstallTest {
    private static final String NS = "monitor";
    private static final String GROUP = "monitoring.coreos.com";
    private static final String VERSION = GROUP + "/v1";
    private static final String ALPHA = GROUP + "/v1alpha1";
    private static final String PREFIX = "platform-kps-kube-promethe-";
    private static final String PROM = PREFIX + "prometheus";
    private static final String ALERT = PREFIX + "alertmanager";
    private static final String STS = "prometheus-" + PROM;
    private static final String CLAIM = STS + "-db-" + STS + "-0";
    private static final String REMOTE = "https://receive.test/api/v1/receive";
    private static final String WEBHOOK = "https://gateway.test/api/alert/webhook?clusterId=c1";
    private static final String PROM_PATH = path(VERSION, "namespaces/monitor/prometheuses/" + PROM);
    private static final String ALERT_PATH = path(VERSION, "namespaces/monitor/alertmanagers/" + ALERT);
    private static final String WEBHOOK_PATH = path(ALPHA, "namespaces/monitor/alertmanagerconfigs/platform-webhook");
    private final List<Map<String, Object>> servers = new ArrayList<>();
    private final List<Map<String, Object>> managers = new ArrayList<>();
    private UninstallFixture f;
    private Map<String, Object> monitor;
    private Map<String, Object> rule;
    private Map<String, Object> claim;

    @BeforeEach
    void setup() throws IOException {
        f = new UninstallFixture("prometheus-operator",
                new ComponentUninstallTarget(NS, "platform-kps", "prometheus-operator", "92.10.1"),
                "kube-prometheus-stack");
        f.definition(GROUP, "v1", "Prometheus", "prometheuses", true, false);
        f.definition(GROUP, "v1", "Alertmanager", "alertmanagers", true, false);
        f.definition(GROUP, "v1", "PrometheusRule", "prometheusrules", true, false);
        f.definition(GROUP, "v1", "ServiceMonitor", "servicemonitors", true, false);
        f.definition(GROUP, "v1", "PodMonitor", "podmonitors", true, false);
        f.definition(GROUP, "v1", "Probe", "probes", true, false);
        f.definition(GROUP, "v1", "ThanosRuler", "thanosrulers", true, false);
        f.definition(GROUP, "v1alpha1", "AlertmanagerConfig", "alertmanagerconfigs", true, false);
        f.definition(GROUP, "v1alpha1", "PrometheusAgent", "prometheusagents", true, false);
        f.definition(GROUP, "v1alpha1", "ScrapeConfig", "scrapeconfigs", true, false);
        f.owned(APPS, "Deployment", "deployments", NS, PREFIX + "operator", Map.of());
        f.owned(APPS, "Deployment", "deployments", NS, "platform-kps-kube-state-metrics", Map.of());
        f.owned(APPS, "DaemonSet", "daemonsets", NS, "platform-kps-prometheus-node-exporter", Map.of());
        f.owned("v1", "Service", "services", "kube-system", PREFIX + "coredns", Map.of());
        Map<String, Object> disk = Map.of("volumeClaimTemplate", Map.of("spec", Map.of("resources",
                Map.of("requests", Map.of("storage", "50Gi")))));
        servers.add(f.owned(VERSION, "Prometheus", "prometheuses", NS, PROM, Map.of("spec", Map.of(
                "storage", disk, "remoteWrite", List.of(Map.of("url", REMOTE))))));
        managers.add(f.owned(VERSION, "Alertmanager", "alertmanagers", NS, ALERT, Map.of("spec", Map.of("storage", disk))));
        monitor = f.owned(VERSION, "ServiceMonitor", "servicemonitors", NS, PREFIX + "kubelet",
                Map.of("spec", Map.of("endpoints", List.of(Map.of("port", "https-metrics")))));
        rule = f.owned(VERSION, "PrometheusRule", "prometheusrules", NS, PREFIX + "platform-allocation",
                Map.of("spec", Map.of("groups", List.of(Map.of("name", "allocation")))));
        f.list(VERSION, "Prometheus", "prometheuses", servers);
        f.list(VERSION, "Alertmanager", "alertmanagers", managers);
        f.list(VERSION, "ServiceMonitor", "servicemonitors", List.of(monitor));
        f.list(VERSION, "PrometheusRule", "prometheusrules", List.of(rule));
        f.deletion(VERSION, "Prometheus", "prometheuses", servers, servers.getFirst());
        f.deletion(VERSION, "Alertmanager", "alertmanagers", managers, managers.getFirst());
        f.noWorkloads();
        f.list("v1", "ConfigMap", "configmaps", List.of());
        f.list("v1", "Namespace", "namespaces", List.of());
        claim = object("v1", "PersistentVolumeClaim", NS, CLAIM, Map.of("spec", Map.of("volumeName", "disk")));
        f.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims", List.of(claim));
        f.publish();
    }

    @AfterEach
    void close() {
        f.close();
    }

    private void webhook(String url, boolean managed) {
        GenericKubernetesResource config = PlatformAlertingObjects.alertmanagerConfig(NS, url);
        Map<String, Object> row = object(ALPHA, "AlertmanagerConfig", NS, "platform-webhook",
                config.getAdditionalProperties());
        if (managed) {
            metadata(row).put("labels", config.getMetadata().getLabels());
        }
        List<Map<String, Object>> rules = new ArrayList<>(List.of(row));
        f.list(ALPHA, "AlertmanagerConfig", "alertmanagerconfigs", rules);
        f.deletion(ALPHA, "AlertmanagerConfig", "alertmanagerconfigs", rules, row);
    }

    /** 正常的默认持久化和远程上报不会造成永久阻断，控制器清理期间不删除数据。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ordinaryStackRetainsPersistentDataAndCredentials(boolean withWebhook) {
        if (withWebhook) {
            webhook(WEBHOOK, true);
        }
        f.removesOnce();
        assertThat(f.api.written("DELETE", PROM_PATH)).contains("Prometheus-" + PROM, "resourceVersion");
        assertThat(f.api.written("DELETE", ALERT_PATH)).contains("Alertmanager-" + ALERT);
        assertThat(f.api.written("DELETE", WEBHOOK_PATH) != null).isEqualTo(withWebhook);
        assertThat(f.api.written("DELETE", "/api/v1/namespaces/monitor/persistentvolumeclaims/" + CLAIM)).isNull();
        assertThat(f.api.written("DELETE", "/api/v1/namespaces/monitor/secrets/platform-alert-token")).isNull();
        assertThat(f.api.written("DELETE", CRDS + "/prometheuses." + GROUP)).isNull();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"MANAGEMENT", "other", ""})
    void managementAndUnverifiedClustersMustKeepTheStack(String role) {
        f.cluster.setClusterRole(role);
        f.blocked("业务集群");
    }

    @ParameterizedTest
    @CsvSource({"v1,ServiceMonitor,servicemonitors", "v1,PodMonitor,podmonitors", "v1,PrometheusRule,prometheusrules",
            "v1,Probe,probes", "v1,Prometheus,prometheuses", "v1,Alertmanager,alertmanagers",
            "v1,ThanosRuler,thanosrulers", "v1alpha1,AlertmanagerConfig,alertmanagerconfigs",
            "v1alpha1,PrometheusAgent,prometheusagents", "v1alpha1,ScrapeConfig,scrapeconfigs", "v1,Extra,extras"})
    void protectsEveryMonitoringTypeAcrossTenants(String version, String kind, String plural) {
        if ("extras".equals(plural)) {
            f.definition(GROUP, version, kind, plural, true, false);
        }
        Map<String, Object> other = object(GROUP + "/" + version, kind, "tenant-b", PROM, Map.of());
        metadata(other).put("labels", Map.of("platform.coding/managed", "true", "release", "platform-kps"));
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(other);
        switch (kind) {
            case "Prometheus" -> rows.addAll(servers);
            case "Alertmanager" -> rows.addAll(managers);
            case "ServiceMonitor" -> rows.add(monitor);
            case "PrometheusRule" -> rows.add(rule);
            default -> { }
        }
        f.list(GROUP + "/" + version, kind, plural, rows);
        f.blocked("tenant-b/");
    }

    @ParameterizedTest
    @ValueSource(strings = {"forbidden", "partial", "missing", "unowned", "wrongNamespace", "duplicate", "grafana",
            "missingProm", "crd", "foreignMonitor", "replaced", "modifiedRule", "modifiedMonitor", "drift",
            "extraRemote", "receive", "externalScrape", "customAlert", "protectedPvc", "deleteOnScale",
            "deleteOnRemoval", "deleteOnStatefulSet", "ownedCrd", "istio", "otel"})
    void refusesIncompleteInventoryAndChangesThatCouldRemoveUserDataOrConfiguration(String change) {
        switch (change) {
            case "forbidden" -> f.api.forbid(path(VERSION, "probes"));
            case "partial" -> f.api.get(path(VERSION, "probes"), Map.of("kind", "ProbeList", "apiVersion", VERSION,
                    "items", List.of(), "metadata", Map.of("remainingItemCount", 1)));
            case "missing" -> f.definitions.removeLast();
            case "unowned" -> {
                metadata(servers.getFirst()).remove("annotations");
                f.api.get(PROM_PATH, servers.getFirst());
            }
            case "wrongNamespace" -> metadata(f.manifest.getFirst()).put("namespace", "tenant");
            case "duplicate" -> f.manifest.add(f.manifest.getFirst());
            case "grafana" -> f.owned(APPS, "Deployment", "deployments", NS, "platform-kps-grafana", Map.of());
            case "missingProm" -> f.list(VERSION, "Prometheus", "prometheuses", List.of());
            case "crd" -> f.owned(CRD, "CustomResourceDefinition", "customresourcedefinitions", null,
                    "prometheuses." + GROUP, Map.of());
            case "foreignMonitor" -> f.owned(VERSION, "ServiceMonitor", "servicemonitors", NS,
                    PREFIX + "tenant", Map.of());
            case "replaced" -> {
                metadata(monitor).put("uid", "other");
                f.list(VERSION, "ServiceMonitor", "servicemonitors", List.of(monitor));
            }
            case "modifiedRule" -> {
                rule.put("spec", Map.of("groups", List.of(Map.of("name", "custom"))));
                f.api.get(path(VERSION, "namespaces/monitor/prometheusrules/" + PREFIX + "platform-allocation"), rule);
                f.list(VERSION, "PrometheusRule", "prometheusrules", List.of(rule));
            }
            case "modifiedMonitor" -> {
                monitor.put("spec", Map.of("endpoints", List.of(Map.of("port", "custom"))));
                f.api.get(path(VERSION, "namespaces/monitor/servicemonitors/" + PREFIX + "kubelet"), monitor);
                f.list(VERSION, "ServiceMonitor", "servicemonitors", List.of(monitor));
            }
            case "drift" -> replacePromSpec("remoteWrite", List.of(Map.of("url", "https://private-other")));
            case "extraRemote" -> replacePromSpec("remoteWrite",
                    List.of(Map.of("url", REMOTE), Map.of("url", "https://private-second")));
            case "receive" -> replacePromSpec("enableRemoteWriteReceiver", true);
            case "externalScrape" -> replacePromSpec("additionalScrapeConfigs", Map.of("name", "other"));
            case "customAlert" -> {
                managers.getFirst().put("spec", Map.of("configSecret", "private-other"));
                f.api.get(ALERT_PATH, managers.getFirst());
                f.list(VERSION, "Alertmanager", "alertmanagers", managers);
            }
            case "protectedPvc" -> {
                metadata(claim).put("ownerReferences", List.of(Map.of("kind", "StatefulSet", "name", STS, "uid", "x")));
                f.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims", List.of(claim));
            }
            case "deleteOnScale" -> replacePromSpec("persistentVolumeClaimRetentionPolicy", Map.of("whenScaled", "Delete"));
            case "deleteOnRemoval" -> replacePromSpec("persistentVolumeClaimRetentionPolicy",
                    Map.of("whenDeleted", "Delete"));
            case "deleteOnStatefulSet" -> f.list(APPS, "StatefulSet", "statefulsets", List.of(object(APPS,
                    "StatefulSet", NS, STS, Map.of("spec", Map.of("template", Map.of("spec", Map.of()),
                            "persistentVolumeClaimRetentionPolicy", Map.of("whenDeleted", "Delete"))))));
            case "ownedCrd" -> metadata(f.definitions.getFirst()).put("ownerReferences",
                    List.of(Map.of("uid", metadata(servers.getFirst()).get("uid"))));
            case "istio" -> f.list(VERSION, "PodMonitor", "podmonitors", List.of(
                    object(VERSION, "PodMonitor", NS, "istio-waypoint", Map.of())));
            case "otel" -> f.list(VERSION, "ServiceMonitor", "servicemonitors", List.of(monitor,
                    object(VERSION, "ServiceMonitor", NS, "platform-otel-gateway", Map.of())));
            default -> throw new AssertionError(change);
        }
        f.list(CRD, "CustomResourceDefinition", "customresourcedefinitions", f.definitions);
        f.publish();
        f.blocked("");
        assertThat(f.api.written("DELETE", PROM_PATH)).isNull();
    }

    private void replacePromSpec(String key, Object value) {
        Map<String, Object> server = servers.getFirst();
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("remoteWrite", List.of(Map.of("url", REMOTE)));
        spec.put(key, value);
        server.put("spec", spec);
        f.api.get(PROM_PATH, server);
        f.list(VERSION, "Prometheus", "prometheuses", servers);
    }

    @ParameterizedTest
    @ValueSource(strings = {"external", "otherCluster", "foreign", "badUrl", "query"})
    void refusesChangedAlertRoutingEvenAtThePlatformName(String change) {
        String url = switch (change) {
            case "external" -> "https://private-other/notify?clusterId=c1";
            case "otherCluster" -> WEBHOOK + "-other";
            case "badUrl" -> "https://private-pass@gateway.test/api/alert/webhook?clusterId=c1";
            case "query" -> WEBHOOK + "&private-other=value";
            default -> WEBHOOK;
        };
        webhook(url, !"foreign".equals(change));
        f.blocked("AlertmanagerConfig");
        assertThat(f.api.written("DELETE", WEBHOOK_PATH)).isNull();
    }

    @Test
    void protectsPrometheusBackedAutoscalingEvenWhenThereAreNoPods() {
        f.definition("keda.sh", "v1alpha1", "ScaledObject", "scaledobjects", true, false);
        Map<String, Object> trigger = Map.of("type", "prometheus", "metadata",
                Map.of("serverAddress", "http://" + PROM + ".monitor.svc:9090"));
        Map<String, Object> scale = object("keda.sh/v1alpha1", "ScaledObject", "tenant", "autoscale",
                Map.of("spec", Map.of("triggers", List.of(trigger))));
        f.list("keda.sh/v1alpha1", "ScaledObject", "scaledobjects", List.of(scale));
        f.blocked("tenant/autoscale");
    }

    @Test
    void protectsConfiguredDashboardDataSource() {
        f.list("v1", "ConfigMap", "configmaps", List.of(object("v1", "ConfigMap", "tenant", "grafana",
                Map.of("data", Map.of("url", "http://prometheus-operated.monitor.svc:9090")))));
        f.blocked("tenant/grafana");
    }

    /** 在同一命名空间可单独填写服务名，端口由客户端或其他配置项给出。 */
    @ParameterizedTest
    @ValueSource(strings = {"prometheus-operated", "http://alertmanager-operated", PROM, ALERT})
    void shortServiceHostInConfigStillDependsOnTheStack(String host) {
        f.list("v1", "ConfigMap", "configmaps", List.of(object("v1", "ConfigMap", NS, "dashboard",
                Map.of("data", Map.of("server", host)))));
        f.blocked("monitor/dashboard");
    }

    @Test
    void directCallsToAlertmanagerAlsoCountAsUsage() {
        f.workload(APPS, "Deployment", "deployments", Map.of("spec", Map.of("containers",
                List.of(Map.of("args", List.of("--notify=http://" + ALERT + ".monitor:9093"))))));
        f.blocked("tenant-b/consumer");
    }

    /** 自身进程也配置 external-url，必须沿 StatefulSet 和 Pod 的控制器 UID 识别。 */
    @ParameterizedTest
    @ValueSource(strings = {"managed", "replaced", "externalPod", "otherController"})
    void onlyTheActualStackMayReferenceItsOwnExternalUrl(String change) {
        Map<String, Object> template = Map.of("spec", Map.of("containers", List.of(
                Map.of("args", List.of("--web.external-url=http://" + PROM + ".monitor:9090")))));
        Map<String, Object> set = object(APPS, "StatefulSet", NS, STS, Map.of("spec",
                Map.of("template", template, "persistentVolumeClaimRetentionPolicy", Map.of("whenDeleted", "Retain"))));
        String root = "replaced".equals(change) ? "foreign" : metadata(servers.getFirst()).get("uid").toString();
        metadata(set).put("ownerReferences", List.of(Map.of("name", PROM, "uid", root, "kind", "Prometheus",
                "apiVersion", VERSION, "controller", !"otherController".equals(change))));
        Map<String, Object> pod = object("v1", "Pod", NS, STS + "-0", template);
        String parent = "externalPod".equals(change) ? "foreign" : metadata(set).get("uid").toString();
        metadata(pod).put("ownerReferences", List.of(Map.of("name", STS, "uid", parent, "kind", "StatefulSet",
                "apiVersion", APPS, "controller", true)));
        f.list(APPS, "StatefulSet", "statefulsets", List.of(set));
        f.list("v1", "Pod", "pods", List.of(pod));
        if ("managed".equals(change)) {
            f.removesOnce();
        } else {
            f.blocked("");
        }
    }

    @Test
    void serviceNameAloneDoesNotAuthorizeAnExternalWorkloadToUseTheStack() {
        Map<String, Object> foreign = object(APPS, "Deployment", NS, STS + "-foreign",
                Map.of("spec", Map.of("template", Map.of("spec", Map.of("containers", List.of(
                        Map.of("args", List.of("--server=http://" + PROM + ".monitor:9090"))))))));
        f.list(APPS, "Deployment", "deployments", List.of(foreign));
        f.blocked("Deployment");
    }

    @Test
    void undeclaredRuleNameCannotBeAddedToTheReleaseUsingACommonPrefix() {
        Map<String, Object> extra = f.owned(VERSION, "PrometheusRule", "prometheusrules", NS, PREFIX + "my-rule",
                Map.of("spec", Map.of("groups", List.of(Map.of("name", "private-rule")))));
        f.list(VERSION, "PrometheusRule", "prometheusrules", List.of(rule, extra));
        f.publish();
        f.blocked("PrometheusRule");
    }

    @Test
    void unexpectedRetentionOnAClaimDuringCleanupProtectsAlertmanager() {
        f.api.afterAttempt("DELETE", PROM_PATH, () -> {
            metadata(claim).put("ownerReferences", List.of(Map.of("name", "alertmanager-" + ALERT, "uid", "x")));
            f.list("v1", "PersistentVolumeClaim", "persistentvolumeclaims", List.of(claim));
        });
        f.confirm();
        assertThat(f.endpoint.apply(f.request).getData().isSuccess()).isFalse();
        assertThat(f.api.written("DELETE", ALERT_PATH)).isNull();
        verifyNoInteractions(f.helm);
    }

    @Test
    void lateMonitorPreventsAnyWrite() {
        f.changesBeforeHelm(() -> f.list(VERSION, "PodMonitor", "podmonitors", List.of(
                object(VERSION, "PodMonitor", "tenant", "late", Map.of()))));
        assertThat(f.api.written("DELETE", PROM_PATH)).isNull();
    }

    @Test
    void roleReassignmentAfterConfirmationPreventsAllWrites() {
        f.changesBeforeHelm(() -> f.cluster.setClusterRole("MANAGEMENT"));
        assertThat(f.api.written("DELETE", PROM_PATH)).isNull();
    }

    @Test
    void conflictDoesNotProceedToHelmOrDeleteOtherData() {
        f.confirm();
        f.api.write("DELETE", PROM_PATH, 409, Map.of("message", "private-conflict"));
        ComponentInstallResultDTO result = f.endpoint.apply(f.request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("核对现场").doesNotContain("private-");
        assertThat(f.api.written("DELETE", ALERT_PATH)).isNull();
        verifyNoInteractions(f.helm);
    }
}

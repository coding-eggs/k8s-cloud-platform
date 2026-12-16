package com.coding.k8sserver.app;

import com.coding.common.models.app.AppNodeDTO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AppWorkloadValuesTest {

    private static AppNodeDTO node(Map<String, Object> params) {
        AppNodeDTO n = new AppNodeDTO();
        n.setKey("web");
        n.setKind("SERVICE");
        n.setParams(params);
        return n;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> workload(Map<String, Object> values) {
        return (Map<String, Object>) values.get("workload");
    }

    static com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row approved(String key) {
        String spec = key.equals("nvidia.com/gpu") ? "geforce-rtx-4090-24gb" : "a100-80gb";
        return new com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row(spec, key,
                key.equals("nvidia.com/gpu") ? "ADMISSION" : "NATIVE_KEY", 4L, 0L, 4L,
                List.of(Map.of("trusted.pool/type", "managed"), Map.of("trusted.pool/type", "external")));
    }

    @Test
    void gpuIsResolvedAtRenderAcrossAllApprovedPoolsAndRemovedCleanlyOnClear() {
        var params = new java.util.LinkedHashMap<String,Object>();
        params.put("image", "nginx");
        params.put("memoryRequest", "4Gi");
        params.put("cpuLimit", "750m");
        params.put("nodeSelector", Map.of("disk", "ssd"));
        params.put("podLabels", Map.of("otel", "active"));
        var expr = Map.of("key", "zone", "operator", "In", "values", List.of("one"));
        var original = Map.of("nodeAffinity", Map.of(AppGpuPlacement.REQUIRED,
                Map.of("nodeSelectorTerms", List.of(Map.of("matchExpressions", List.of(expr))))));
        params.put("podAffinity", original);
        var cpuOnly = AppWorkloadValues.build("a", "app", 1, node(params));
        for (var key : List.of("nvidia.com/gpu", "devices.example/a100")) {
            var approved = approved(key);
            params.put("gpuSpecId", approved.specId());
            params.put("gpuCards", 2);
            var w = workload(AppWorkloadValues.build("a", "app", 1, node(params), List.of(), approved));
            assertThat(w.get("podLabels")).isEqualTo(Map.of("otel", "active", "platform.io/gpu-spec", approved.specId()));
            var resources = AppGpuPlacement.map(w.get("resources"));
            assertThat(resources.get("limits")).isEqualTo(Map.of("cpu", "750m", "memory", "1Gi", key, "2"));
            assertThat(resources.get("requests")).isEqualTo(Map.of("cpu", "100m", "memory", "4Gi"));
            assertThat(w.get("nodeSelector")).isEqualTo(Map.of("disk", "ssd"));
            var na = AppGpuPlacement.map(AppGpuPlacement.map(w.get("affinity")).get("nodeAffinity"));
            var terms = AppGpuPlacement.list(AppGpuPlacement.map(na.get(AppGpuPlacement.REQUIRED)).get("nodeSelectorTerms"));
            assertThat(terms).hasSize(2);
            for (var term : terms) {
                var expressions = AppGpuPlacement.list(AppGpuPlacement.map(term).get("matchExpressions"));
                assertThat(expressions).hasSize(2);
                assertThat(expressions.getFirst()).isEqualTo(expr);
            }
            assertThat(workload(AppWorkloadValues.build("a", "app", 2, node(params), List.of(), approved))).isEqualTo(w);
        }
        params.put("nodeSelector", Map.of("trusted.pool/type", "shared"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                AppWorkloadValues.build("a","app",1,node(params),List.of(),approved("devices.example/a100")))
                .hasMessageContaining("节点标签");
        params.put("nodeSelector", Map.of("disk", "ssd"));
        params.remove("gpuSpecId");
        params.remove("gpuCards");
        assertThat(AppWorkloadValues.build("a", "app", 1, node(params))).isEqualTo(cpuOnly);
    }

    @Test
    void mapsBasicParamsAndAppliesDefaults() {
        Map<String, Object> v = AppWorkloadValues.build("app_1", "demo", 3,
                node(Map.of("image", "nginx:1.27")));

        assertThat(v).containsEntry("app", Map.of("id", "app_1", "slug", "demo", "revision", 3));
        Map<String, Object> w = workload(v);
        assertThat(w).containsEntry("key", "web").containsEntry("mode", "service")
                .containsEntry("image", "nginx:1.27").containsEntry("replicas", 1);
        Map<String, Object> res = (Map<String, Object>) w.get("resources");
        assertThat(res.get("requests")).isEqualTo(Map.of("cpu", "100m", "memory", "128Mi"));
        assertThat(res.get("limits")).isEqualTo(Map.of("cpu", "1", "memory", "1Gi"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void splitsPlainEnvAndSecretRefs() {
        AppNodeDTO n = node(Map.of(
                "image", "nginx",
                "env", List.of(
                        Map.of("name", "MODE", "value", "prod"),
                        Map.of("name", "DB_PASSWORD", "secret", true, "secretName", "demo-db", "secretKey", "password"))));
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1, n));

        assertThat((List<Object>) w.get("env")).containsExactly(Map.of("name", "MODE", "value", "prod"));
        assertThat((List<Object>) w.get("secretEnv")).containsExactly(
                Map.of("name", "DB_PASSWORD", "secretName", "demo-db", "secretKey", "password"));
    }

    @Test
    void rejectsSecretRefWithoutSecretName() {
        AppNodeDTO n = node(Map.of(
                "image", "nginx",
                "env", List.of(Map.of("name", "DB_PASSWORD", "secret", true))));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> AppWorkloadValues.build("app_1", "demo", 1, n))
                .hasMessageContaining("没填 Secret 名");
    }

    @Test
    void probeDefaultsOnAndCanBeDisabled() {
        Map<String, Object> on = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx"))));
        assertThat((Map<String, Object>) on.get("probe")).containsEntry("enabled", true);

        Map<String, Object> off = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "probeEnabled", false))));
        assertThat((Map<String, Object>) off.get("probe")).containsEntry("enabled", false);
    }

    @Test
    void rejectsMissingImage() {
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> AppWorkloadValues.build("app_1", "demo", 1, node(Map.of())))
                .hasMessageContaining("请填写镜像");
    }

    @Test
    void workerNeverGetsPersistenceOrService() {
        AppNodeDTO n = new AppNodeDTO();
        n.setKey("jobs");
        n.setKind("WORKER");
        n.setParams(Map.of("image", "busybox", "persistenceEnabled", true, "expose", "nodeport"));

        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1, n));

        assertThat(w).containsEntry("mode", "worker");
        assertThat((Map<String, Object>) w.get("persistence")).containsEntry("enabled", false);
        assertThat((Map<String, Object>) w.get("expose")).containsEntry("type", "none").containsEntry("nodePort", 0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void nodePortIsPassedOnlyWhenExposedAsNodePort() {
        Map<String, Object> fixed = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "port", 80, "expose", "nodeport", "nodePort", 30080))));
        assertThat((Map<String, Object>) fixed.get("expose"))
                .containsEntry("type", "nodeport").containsEntry("nodePort", 30080);

        Map<String, Object> stray = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "port", 80, "nodePort", 30080))));
        assertThat((Map<String, Object>) stray.get("expose"))
                .containsEntry("type", "none").containsEntry("nodePort", 0);
    }

    private static com.coding.common.models.app.AppInjectDTO inline(String name, String value) {
        com.coding.common.models.app.AppInjectDTO d = com.coding.common.models.app.AppInjectDTO.value(name, value);
        d.setInline(true);
        return d;
    }

    @Test
    @SuppressWarnings("unchecked")
    void inlineInjectGoesToInlineEnvNotConfigMapEnv() {
        List<com.coding.common.models.app.AppInjectDTO> inject = List.of(
                com.coding.common.models.app.AppInjectDTO.secret("_REF_0", "demo-db", "password"),
                inline("DB_URL", "jdbc://u:$(_REF_0)@h"),
                com.coding.common.models.app.AppInjectDTO.value("PLAIN", "x"));
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx")), inject));

        assertThat((List<Object>) w.get("inlineEnv")).containsExactly(
                Map.of("name", "DB_URL", "value", "jdbc://u:$(_REF_0)@h"));
        assertThat((List<Object>) w.get("env")).containsExactly(Map.of("name", "PLAIN", "value", "x"));
        assertThat((List<Object>) w.get("secretEnv")).hasSize(1);
    }

    private static String hash(int revision, String envValue) {
        AppNodeDTO n = node(Map.of("image", "nginx", "env", List.of(Map.of("name", "A", "value", envValue))));
        return (String) workload(AppWorkloadValues.build("app_1", "demo", revision, n)).get("configHash");
    }

    @Test
    void configHashFollowsEnvButNotRevision() {
        assertThat(hash(1, "a")).isNotBlank().isEqualTo(hash(2, "a"));
        assertThat(hash(1, "a")).isNotEqualTo(hash(1, "b"));
    }

    @Test
    void configHashCoversInlineAndSecretRefs() {
        AppNodeDTO n = node(Map.of("image", "nginx"));
        String base = (String) workload(AppWorkloadValues.build("a", "d", 1, n)).get("configHash");
        String withInline = (String) workload(AppWorkloadValues.build("a", "d", 1, n,
                List.of(inline("U", "v")))).get("configHash");
        String withRef = (String) workload(AppWorkloadValues.build("a", "d", 1, n,
                List.of(com.coding.common.models.app.AppInjectDTO.secret("P", "s", "k")))).get("configHash");
        assertThat(List.of(base, withInline, withRef)).doesNotHaveDuplicates();
    }

    private static Map<String, Object> withFiles(List<Map<String, Object>> files) {
        return Map.of("image", "nginx", "configFiles", files);
    }

    @Test
    @SuppressWarnings("unchecked")
    void configFilesBecomeKeyedEntriesForTheFilesConfigMap() {
        Map<String, Object> w = workload(AppWorkloadValues.build("a", "d", 1, node(withFiles(List.of(
                Map.of("path", "/etc/app/app.yaml", "content", "a: 1\n"),
                Map.of("path", "/etc/nginx/conf.d/default.conf", "content", "server {}"))))));

        assertThat((List<Object>) w.get("configFiles")).containsExactly(
                Map.of("key", "file-0", "path", "/etc/app/app.yaml", "content", "a: 1\n"),
                Map.of("key", "file-1", "path", "/etc/nginx/conf.d/default.conf", "content", "server {}"));
        assertThat((List<Object>) workload(AppWorkloadValues.build("a", "d", 1,
                node(Map.of("image", "nginx")))).get("configFiles")).isEmpty();
    }

    @Test
    void configHashCoversConfigFiles() {
        String none = (String) workload(AppWorkloadValues.build("a", "d", 1,
                node(Map.of("image", "nginx")))).get("configHash");
        String v1 = (String) workload(AppWorkloadValues.build("a", "d", 1,
                node(withFiles(List.of(Map.of("path", "/etc/a.conf", "content", "x=1")))))).get("configHash");
        String v2 = (String) workload(AppWorkloadValues.build("a", "d", 1,
                node(withFiles(List.of(Map.of("path", "/etc/a.conf", "content", "x=2")))))).get("configHash");
        String moved = (String) workload(AppWorkloadValues.build("a", "d", 1,
                node(withFiles(List.of(Map.of("path", "/etc/b.conf", "content", "x=1")))))).get("configHash");
        String again = (String) workload(AppWorkloadValues.build("a", "d", 2,
                node(withFiles(List.of(Map.of("path", "/etc/a.conf", "content", "x=1")))))).get("configHash");

        assertThat(List.of(none, v1, v2, moved)).doesNotHaveDuplicates();
        assertThat(again).isEqualTo(v1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void imagePullSecretsPassThrough() {
        Map<String, Object> w = workload(AppWorkloadValues.build("a", "d", 1,
                node(Map.of("image", "nginx", "imagePullSecrets", List.of("harbor-cred")))));
        assertThat((List<Object>) w.get("imagePullSecrets")).containsExactly("harbor-cred");
        assertThat((List<Object>) workload(AppWorkloadValues.build("a", "d", 1,
                node(Map.of("image", "nginx")))).get("imagePullSecrets")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void autoscalingDefaultsTargetCpu60AndNoMemory() {
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "autoscalingEnabled", true))));
        Map<String, Object> a = (Map<String, Object>) w.get("autoscaling");
        assertThat(a).containsEntry("enabled", true).containsEntry("targetCpu", 60).containsEntry("targetMemory", 0);
    }

    @Test
    @SuppressWarnings("unchecked")
    void injectionParamsPassThrough() {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("image", "nginx");
        params.put("port", 80);
        params.put("podAnnotations", Map.of("a", "1"));
        params.put("podLabels", Map.of("istio.io/dataplane-mode", "ambient"));
        params.put("serviceLabels", Map.of("istio.io/use-waypoint", "wp"));
        params.put("extraEnv", List.of(Map.of("name", "OTEL_SERVICE_NAME", "value", "demo-web")));
        params.put("logMountDir", "/var/log/nginx");
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1, node(params)));
        assertThat(w).containsEntry("podAnnotations", Map.of("a", "1"))
                .containsEntry("podLabels", Map.of("istio.io/dataplane-mode", "ambient"))
                .containsEntry("serviceLabels", Map.of("istio.io/use-waypoint", "wp"))
                .containsEntry("extraEnv", List.of(Map.of("name", "OTEL_SERVICE_NAME", "value", "demo-web")))
                .containsEntry("logVolume", Map.of("enabled", true, "mountDir", "/var/log/nginx"));

        Map<String, Object> bare = workload(AppWorkloadValues.build("app_1", "demo", 1, node(Map.of("image", "nginx"))));
        assertThat(bare).containsEntry("podAnnotations", Map.of()).containsEntry("podLabels", Map.of())
                .containsEntry("serviceLabels", Map.of()).containsEntry("extraEnv", List.of())
                .containsEntry("logVolume", Map.of("enabled", false, "mountDir", ""));
    }

    @Test
    void configHashIgnoresInjection() {
        Map<String, Object> base = Map.of("image", "nginx", "env", List.of(Map.of("name", "A", "value", "1")));
        Map<String, Object> injected = new java.util.LinkedHashMap<>(base);
        injected.put("podAnnotations", Map.of("a", "1"));
        injected.put("extraEnv", List.of(Map.of("name", "X", "value", "y")));
        assertThat(workload(AppWorkloadValues.build("app_1", "demo", 1, node(injected))).get("configHash"))
                .isEqualTo(workload(AppWorkloadValues.build("app_1", "demo", 1, node(base))).get("configHash"));
    }

    @Test
    void routeValuesFromParams() {
        Map<String, Object> v = AppWorkloadValues.build("app_1", "demo", 1, node(Map.of("image", "nginx",
                "port", 8080, "route",
                Map.of("kind", "tcp", "parentName", "platform-ingress", "sectionName", "p20002"))));
        assertThat(workload(v).get("route")).isEqualTo(Map.of("enabled", true, "kind", "tcp",
                "parentName", "platform-ingress", "sectionName", "p20002", "port", 8080,
                "canary", Map.of("enabled", false)));
        // 网关方式下 Service 保持 ClusterIP
        assertThat(workload(v).get("expose")).isEqualTo(Map.of("type", "none", "port", 8080, "nodePort", 0,
                "portName", "http"));
    }

    @Test
    void invalidPrefixMustNotSilentlyRenderACatchAllRoute() {
        for (var bad : List.of("/private/../public", "/api?x=1", "relative", 123)) {
            var route = Map.of("kind", "http", "parentName", "platform-ingress", "sectionName", "p20003-https",
                    "pathPrefix", bad);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    values(Map.of("image", "nginx", "port", 8080, "route", route)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void noRouteForWorker() {
        AppNodeDTO n = node(Map.of("image", "busybox", "route",
                Map.of("kind", "http", "parentName", "platform-ingress", "sectionName", "p20000")));
        n.setKind("WORKER");
        assertThat(workload(AppWorkloadValues.build("app_1", "demo", 1, n)).get("route"))
                .isEqualTo(Map.of("enabled", false));
    }

    @Test
    void noRouteWithoutParam() {
        assertThat(workload(AppWorkloadValues.build("app_1", "demo", 1, node(Map.of("image", "nginx"))))
                .get("route")).isEqualTo(Map.of("enabled", false));
    }

    @Test
    @SuppressWarnings("unchecked")
    void tcpProbeTypeReachesValues() {
        Map<String, Object> tcp = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "probeType", "tcp"))));
        assertThat((Map<String, Object>) tcp.get("probe")).containsEntry("type", "tcp");

        Map<String, Object> dflt = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx"))));
        assertThat((Map<String, Object>) dflt.get("probe")).containsEntry("type", "http");
    }

    @Test
    @SuppressWarnings("unchecked")
    void routeCarriesCanaryBackend() {
        Map<String, Object> header = new java.util.LinkedHashMap<>();
        header.put("name", "x-canary");
        header.put("value", "true");
        Map<String, Object> canary = new java.util.LinkedHashMap<>();
        canary.put("service", "shop-api-canary");
        canary.put("weight", 130);
        canary.put("header", header);
        Map<String, Object> on = (Map<String, Object>) workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "port", 8080, "route", Map.of("kind", "http",
                        "parentName", "platform-ingress", "sectionName", "p20000", "canary", canary))))).get("route");
        assertThat((Map<String, Object>) on.get("canary")).containsEntry("enabled", true)
                .containsEntry("service", "shop-api-canary").containsEntry("weight", 100)
                .containsEntry("headerName", "x-canary").containsEntry("headerValue", "true");

        Map<String, Object> tcp = (Map<String, Object>) workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "port", 8080, "route", Map.of("kind", "tcp",
                        "parentName", "platform-ingress", "sectionName", "p20000", "canary", canary))))).get("route");
        assertThat((Map<String, Object>) tcp.get("canary")).containsEntry("enabled", true).containsEntry("headerName", "");

        Map<String, Object> off = (Map<String, Object>) workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "port", 8080, "route", Map.of("kind", "http",
                        "parentName", "platform-ingress", "sectionName", "p20000"))))).get("route");
        assertThat((Map<String, Object>) off.get("canary")).containsEntry("enabled", false);
    }

    // ---------- 内部灰度（2026-11-09）：Service 端口名、网格路由 ----------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> expose(Map<String, Object> values) {
        return (Map<String, Object>) workload(values).get("expose");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> meshRoute(Map<String, Object> values) {
        return (Map<String, Object>) workload(values).get("meshRoute");
    }

    private static Map<String, Object> values(Map<String, Object> params) {
        return AppWorkloadValues.build("app_1", "demo", 1, node(params));
    }

    @Test
    void portNameFollowsProtocol() {
        assertThat(expose(values(Map.of("image", "x", "port", 80, "protocol", "tcp")))).containsEntry("portName", "tcp");
        assertThat(expose(values(Map.of("image", "x", "port", 80)))).containsEntry("portName", "http");
    }

    @Test
    @SuppressWarnings("unchecked")
    void meshRouteParsedAndClamped() {
        Map<String, Object> mr = Map.of("kind", "http", "canary", Map.of("service", "shop-api-canary", "weight", 150,
                "header", Map.of("name", "x-canary", "value", "true")));
        Map<String, Object> v = meshRoute(values(Map.of("image", "x", "port", 80, "meshRoute", mr)));
        assertThat(v).containsEntry("enabled", true).containsEntry("kind", "http").containsEntry("port", 80);
        assertThat((Map<String, Object>) v.get("canary")).containsEntry("weight", 100)
                .containsEntry("headerName", "x-canary");
    }

    @Test
    @SuppressWarnings("unchecked")
    void meshRouteAbsentOrTcpDropsHeader() {
        assertThat(meshRoute(values(Map.of("image", "x", "port", 80)))).containsEntry("enabled", false);
        Map<String, Object> tcp = Map.of("kind", "tcp", "canary",
                Map.of("service", "s-canary", "weight", 10, "header", Map.of("name", "x", "value", "y")));
        assertThat((Map<String, Object>) meshRoute(values(Map.of("image", "x", "port", 80, "meshRoute", tcp)))
                .get("canary")).containsEntry("headerName", "");
    }

    // ---------- 调度与挂载（2026-11-09） ----------

    @Test
    @SuppressWarnings("unchecked")
    void schedulingParamsPassThrough() {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("image", "nginx");
        params.put("nodeSelector", Map.of("disktype", "ssd"));
        params.put("tolerations", List.of(Map.of("key", "dedicated", "operator", "Equal", "value", "app",
                "effect", "NoSchedule", "tolerationSeconds", 60)));
        params.put("podAffinity", Map.of("nodeAffinity",
                Map.of("requiredDuringSchedulingIgnoredDuringExecution", Map.of())));
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1, node(params)));

        assertThat(w).containsEntry("nodeSelector", Map.of("disktype", "ssd"));
        assertThat((List<Object>) w.get("tolerations")).containsExactly(Map.of("key", "dedicated",
                "operator", "Equal", "value", "app", "effect", "NoSchedule", "tolerationSeconds", 60));
        assertThat((Map<String, Object>) w.get("affinity")).containsKey("nodeAffinity");
    }

    @Test
    @SuppressWarnings("unchecked")
    void tolerationWithEmptyKeyOnlyForExists() {
        List<Map<String, Object>> tolerations = List.of(
                Map.of("key", "", "operator", "Exists", "effect", "NoSchedule"),
                Map.of("key", "", "operator", "Equal"));
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "tolerations", tolerations))));

        assertThat((List<Object>) w.get("tolerations")).containsExactly(
                Map.of("key", "", "operator", "Exists", "effect", "NoSchedule"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void bareWorkloadHasEmptySchedulingAndMounts() {
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1, node(Map.of("image", "nginx"))));
        assertThat(w).containsEntry("nodeSelector", Map.of()).containsEntry("tolerations", List.of())
                .containsEntry("affinity", Map.of()).containsEntry("extraVolumes", List.of())
                .containsEntry("extraVolumeMounts", List.of());
    }

    @Test
    @SuppressWarnings("unchecked")
    void podVolumesAndMountsPassThrough() {
        List<Map<String, Object>> volumes = List.of(
                Map.of("name", "cache", "emptyDir", Map.of()),
                Map.of("name", "data", "persistentVolumeClaim", Map.of("claimName", "my-pvc")),
                Map.of("name", "cfg", "configMap", Map.of("name", "my-cm")),
                Map.of("name", "sec", "secret", Map.of("secretName", "my-secret")),
                Map.of("name", "host", "hostPath", Map.of("path", "/var/log", "type", "Directory")));
        List<Map<String, Object>> mounts = List.of(
                Map.of("name", "cache", "mountPath", "/cache"),
                Map.of("name", "data", "mountPath", "/mnt/data", "readOnly", true, "subPath", "a/b"));
        Map<String, Object> w = workload(AppWorkloadValues.build("app_1", "demo", 1,
                node(Map.of("image", "nginx", "podVolumes", volumes, "podVolumeMounts", mounts))));

        assertThat((List<Object>) w.get("extraVolumes")).isEqualTo(volumes);
        assertThat((List<Object>) w.get("extraVolumeMounts")).isEqualTo(mounts);
    }
}

package com.coding.platformapi.app;

import com.coding.common.exception.CloudPlatformException;
import org.assertj.core.api.AbstractThrowableAssert;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证期望配置中各资源字段的保留、清除与组合校验。 */
class AppServiceDesiredTest {

    @Test
    void gpuFieldsRoundTripOrClearTogetherWithoutTouchingCpuAndMemory() {
        Map<String, Object> desired = base();
        desired.put("cpuLimit", "800m");
        desired.put("memoryRequest", "768Mi");
        Map<String, Object> cpuOnly = AppServiceDesired.normalize(desired);
        desired.put("gpuSpecId", "geforce-rtx-4090-24gb");
        desired.put("gpuCards", 2);
        Map<String, Object> gpu = AppServiceDesired.normalize(desired);
        assertThat(AppServiceDesired.normalize(gpu)).isEqualTo(gpu);
        assertThat(gpu).containsEntry("gpuCards", 2).containsEntry("gpuSpecId", "geforce-rtx-4090-24gb");
        gpu.put("gpuUpdateStrategy","ReleaseFirst");
        assertThat(AppServiceDesired.normalize(gpu)).containsEntry("gpuUpdateStrategy","ReleaseFirst");
        gpu.put("gpuUpdateStrategy","unknown");
        assertThatThrownBy(() -> AppServiceDesired.normalize(gpu)).hasMessageContaining("GPU 更新策略");
        gpu.remove("gpuUpdateStrategy");
        gpu.remove("gpuCards");
        assertThatThrownBy(() -> AppServiceDesired.normalize(gpu)).hasMessageContaining("正整数");
        gpu.remove("gpuSpecId");
        assertThat(AppServiceDesired.normalize(gpu)).isEqualTo(cpuOnly);
        for (Object count : List.of(0, -2, 0.5, 4294967297L, "2")) {
            desired.put("gpuCards", count);
            assertThatThrownBy(() -> AppServiceDesired.normalize(desired)).hasMessageContaining("主容器");
        }
        desired.remove("gpuSpecId");
        assertThatThrownBy(() -> AppServiceDesired.normalize(desired)).hasMessageContaining("规格");
    }

    private static Map<String, Object> with(String name, String value) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("env", List.of(Map.of("name", name, "kind", "LITERAL", "value", value)));
        return d;
    }

    @Test
    void benignNamesThatContainSensitiveWordsDoNotWarn() {
        assertThat(AppServiceDesired.warnings(with("TOKEN_TTL", "3600"))).isEmpty();
        assertThat(AppServiceDesired.warnings(with("MAX_TOKENS", "4096"))).isEmpty();
        assertThat(AppServiceDesired.warnings(with("PASSWORD_MIN_LENGTH", "8"))).isEmpty();
    }

    @Test
    void plainTextCredentialWarns() {
        assertThat(AppServiceDesired.warnings(with("DB_PASSWORD", "hunter2"))).hasSize(1);
        assertThat(AppServiceDesired.warnings(with("DB_PASSWORD", "hunter2${api.host}"))).hasSize(1);
        assertThat(AppServiceDesired.warnings(with("STRIPE_API_KEY", "sk_live_x"))).hasSize(1);
        assertThat(AppServiceDesired.warnings(with("AUTH_TOKEN", "abc"))).hasSize(1);
        assertThat(AppServiceDesired.warnings(with("APP_SECRET", "abc"))).hasSize(1);
    }

    @Test
    void pureReferenceDoesNotWarn() {
        assertThat(AppServiceDesired.warnings(with("DB_PASSWORD", "${db.password}"))).isEmpty();
    }

    @Test
    void underscoreOnlyNamesDoNotThrow() {
        assertThat(AppServiceDesired.warnings(with("_", "x"))).isEmpty();
        assertThat(AppServiceDesired.warnings(with("__", "x"))).isEmpty();
        assertThat(AppServiceDesired.warnings(with(".-", "x"))).isEmpty();
    }

    @Test
    void dottedAndDashedNamesAreSplitForTheSensitiveCheck() {
        assertThat(AppServiceDesired.warnings(with("spring.datasource.password", "hunter2"))).hasSize(1);
        assertThat(AppServiceDesired.warnings(with("auth-token", "abc"))).hasSize(1);
        assertThat(AppServiceDesired.warnings(with("stripe.api.key", "sk"))).hasSize(1);
        assertThat(AppServiceDesired.warnings(with("spring.datasource.url", "jdbc:x"))).isEmpty();
    }

    @Test
    void envNamesFollowTheLegacyKubernetesRule() {
        for (String ok : List.of("spring.datasource.url", "my-var", "_X", ".hidden", "A1_b.c-d")) {
            Map<String, Object> d = base();
            d.put("env", List.of(Map.of("name", ok, "kind", "LITERAL", "value", "v")));
            assertThat(AppServiceDesired.normalize(d)).containsKey("env");
        }
        for (String bad : List.of("1abc", "a b", "a=b", "a:b", "")) {
            Map<String, Object> d = base();
            d.put("env", List.of(Map.of("name", bad, "kind", "LITERAL", "value", "v")));
            rejects(d).hasMessageContaining("环境变量名不合法");
        }
    }

    /** 手工添加和晋级补入变量都在保存之前拦截隐藏变量保留前缀。 */
    @Test
    void rejectsReservedNamesForValuesReferencesAndExplicitSecrets() {
        for (String kind : List.of("LITERAL", "REF", "SECRET")) {
            Map<String, Object> desired = base();
            desired.put("env", List.of(Map.of("name", " _REF_any ", "kind", kind,
                    "value", "${db.host}", "secretName", "demo", "secretKey", "password")));
            rejects(desired).hasMessageContaining("_REF_any").hasMessageContaining("保留前缀");
        }
        Map<String, Object> permitted = base();
        permitted.put("env", List.of(Map.of("name", "_ref_0", "value", "plain"),
                Map.of("name", "MY_REF_1", "value", "${db.host}")));
        assertThat(AppServiceDesired.envRows(AppServiceDesired.normalize(permitted)))
                .extracting(AppEnvResolver.AppEnvRow::kind).containsExactly("LITERAL", "REF");
    }

    /** 允许源文本中保留原生变量和美元符号，保存时不提前写入隐藏变量或改变快照。 */
    @Test
    void normalizedEnvironmentKeepsOriginalTextAndSecretKeySpelling() {
        String text = "$(USER)/$${db.password}";
        Map<String, Object> initial = base();
        initial.put("env", List.of(Map.of("name", "ENDPOINT", "value", text),
                Map.of("name", "ON", "kind", "secret", "secretName", "no", "secretKey", "001")));
        Map<String, Object> normalized = AppServiceDesired.normalize(initial);
        assertThat(normalized.get("env")).isEqualTo(List.of(Map.of("name", "ENDPOINT", "kind", "REF", "value", text),
                Map.of("name", "ON", "kind", "SECRET", "secretName", "no", "secretKey", "001")));
        assertThat(AppServiceDesired.normalize(normalized)).isEqualTo(normalized);
    }

    // ---------------------------------------------------------------- 配置文件

    @Test
    void gatewayHttpsRequiresOnlyExposeAndKeepsHttpBehindTheGateway() {
        Map<String, Object> d = base();
        d.put("expose", "gateway-https");
        Map<String, Object> spec = AppServiceDesired.normalize(d);
        assertThat(spec).doesNotContainKeys("gatewayTlsSecret", "gatewayHostname", "gatewayPathPrefix");
        assertThat(AppServiceDesired.gatewayProtocol(spec)).isEqualTo("HTTPS");
        d.put("probeType", "tcp");
        d.put("gatewayPathPrefix", "/api/hooks/");
        Map<String, Object> limited = AppServiceDesired.normalize(d);
        assertThat(limited).containsEntry("gatewayPathPrefix", "/api/hooks");
        assertThat(AppServiceDesired.normalize(limited)).isEqualTo(limited);
        assertThat(AppServiceDesired.serviceProtocol(limited)).isEqualTo("HTTP");
        d.put("gatewayPathPrefix", "/");
        assertThat(AppServiceDesired.normalize(d)).doesNotContainKey("gatewayPathPrefix");
    }

    @Test
    void gatewayHttpsRejectsOverridesAndInvalidRouteRestrictions() {
        Map<String, Object> d = base();
        d.put("expose", "gateway-https");
        for (String field : List.of("gatewayTlsSecret", "gatewayHostname", "gatewaySecretNamespace")) {
            d.put(field, "other");
            assertThatThrownBy(() -> AppServiceDesired.normalize(d)).hasMessageContaining(field);
            d.remove(field);
        }
        for (String bad : List.of("api", "/a//b", "/../foo", "/a/.", "/a?b", "/x%2fy", "/" + "x".repeat(512))) {
            d.put("gatewayPathPrefix", bad);
            assertThatThrownBy(() -> AppServiceDesired.normalize(d)).hasMessageContaining("路径前缀");
        }
        d.put("gatewayPathPrefix", "/api");
        d.put("expose", "gateway-http");
        assertThatThrownBy(() -> AppServiceDesired.normalize(d)).hasMessageContaining("只有网关 HTTPS");
    }

    private static Map<String, Object> base() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("imageRepo", "harbor.local/demo/api");
        d.put("imageTag", "1");
        d.put("port", 8080);
        return d;
    }

    private static Map<String, Object> file(String path, String content) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("path", path);
        f.put("content", content);
        return f;
    }

    private static Map<String, Object> withFiles(Object... files) {
        Map<String, Object> d = base();
        d.put("configFiles", List.of(files));
        return d;
    }

    private static AbstractThrowableAssert<?, ? extends Throwable> rejects(Map<String, Object> raw) {
        return Assertions.assertThatThrownBy(() -> AppServiceDesired.normalize(raw))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void configFilesSurviveNormalizeAndAreReadBack() {
        Map<String, Object> d = AppServiceDesired.normalize(withFiles(
                file("/etc/app/app.yaml", "db: ${db.host}:${db.port}\n"),
                file("/etc/nginx/nginx.conf", "")));

        assertThat(AppServiceDesired.configFiles(d)).containsExactly(
                Map.of("path", "/etc/app/app.yaml", "content", "db: ${db.host}:${db.port}\n"),
                Map.of("path", "/etc/nginx/nginx.conf", "content", ""));
    }

    @Test
    void emptyConfigFilesAreOmittedSoTheyNeverShowAsAPendingChange() {
        Map<String, Object> d = base();
        d.put("configFiles", List.of());
        assertThat(AppServiceDesired.normalize(d)).doesNotContainKey("configFiles");
        assertThat(AppServiceDesired.normalize(base())).doesNotContainKey("configFiles");
    }

    @Test
    void configFilePathMustBeAbsoluteCleanAndAFile() {
        rejects(withFiles(file("etc/app.yaml", "x"))).hasMessageContaining("绝对路径");
        rejects(withFiles(file("/etc/../root/x", "x"))).hasMessageContaining("..");
        rejects(withFiles(file("/etc/./x", "x")));
        rejects(withFiles(file("/etc//x", "x")));
        rejects(withFiles(file("/etc/app/", "x")));
        rejects(withFiles(file("/", "x")));
        rejects(withFiles(file("/etc/my app.conf", "x")));
        rejects(withFiles(file("", "x")));
    }

    @Test
    void configFilePathsMustNotRepeatOrNest() {
        rejects(withFiles(file("/etc/a.conf", "1"), file("/etc/a.conf", "2"))).hasMessageContaining("重复");
        rejects(withFiles(file("/etc/app", "1"), file("/etc/app/x.conf", "2"))).hasMessageContaining("/etc/app");
    }

    @Test
    void configFileMustNotCollideWithThePersistentVolumeMount() {
        Map<String, Object> d = withFiles(file("/data/app.conf", "x"));
        d.put("persistenceEnabled", true);
        rejects(d).hasMessageContaining("/data");

        Map<String, Object> custom = withFiles(file("/var/lib/app", "x"));
        custom.put("persistenceEnabled", true);
        custom.put("mountPath", "/var/lib/app/data");
        rejects(custom).hasMessageContaining("/var/lib/app/data");

        // 没开持久化（或后台进程）就没有数据卷，不冲突
        assertThat(AppServiceDesired.normalize(withFiles(file("/data/app.conf", "x")))).containsKey("configFiles");
        Map<String, Object> worker = withFiles(file("/data/app.conf", "x"));
        worker.remove("port");
        worker.put("persistenceEnabled", true);
        assertThat(AppServiceDesired.normalize(worker)).containsKey("configFiles");
    }

    @Test
    void configFileContentMustNotReferenceCredentials() {
        rejects(withFiles(file("/etc/app.yaml", "password: ${db.password}")))
                .hasMessageContaining("${db.password}")
                .hasMessageContaining("host、port、address、url");
        rejects(withFiles(file("/etc/app.yaml", "user: ${db.username}")))
                .hasMessageContaining("${db.username}");
        rejects(withFiles(file("/etc/app.yaml", "x: ${db.host")))
                .hasMessageContaining("引用格式");
    }

    @Test
    void referencesIncludeConfigFileContent() {
        Map<String, Object> d = AppServiceDesired.normalize(withFiles(
                file("/etc/app.yaml", "cache: ${cache.address}\nupstream: ${api.url}")));
        assertThat(AppServiceDesired.references(d)).containsExactlyInAnyOrder("cache", "api");
    }

    // ------------------------------------------------------------------ 对外暴露

    private static Map<String, Object> svc(Object... kv) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("imageRepo", "nginx");
        d.put("imageTag", "1");
        d.put("port", 80);
        for (int i = 0; i + 1 < kv.length; i += 2) {
            d.put((String) kv[i], kv[i + 1]);
        }
        return d;
    }

    @Test
    void noneAndBlankExposeAreNotStored() {
        assertThat(AppServiceDesired.normalize(svc("expose", "none"))).doesNotContainKey("expose");
        assertThat(AppServiceDesired.normalize(svc("expose", ""))).doesNotContainKey("expose");
        assertThat(AppServiceDesired.normalize(svc())).doesNotContainKey("expose");
    }

    @Test
    void nodePortIsNormalizedAndOptional() {
        Map<String, Object> auto = AppServiceDesired.normalize(svc("expose", "NodePort"));
        assertThat(auto).containsEntry("expose", "nodeport").doesNotContainKey("nodePort");
        assertThat(AppServiceDesired.nodePort(auto)).isNull();

        Map<String, Object> fixed = AppServiceDesired.normalize(svc("expose", "nodeport", "nodePort", "30080"));
        assertThat(fixed).containsEntry("nodePort", 30080);
        assertThat(AppServiceDesired.nodePort(fixed)).isEqualTo(30080);
    }

    @Test
    void nodePortOutOfRangeOrWithoutExposeIsRejected() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("expose", "nodeport", "nodePort", 8080)))
                .hasMessageContaining("30000-32767");
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("nodePort", 30080)))
                .hasMessageContaining("只有选择 NodePort");
    }

    @Test
    void unsupportedExposeAndWorkerExposeAreRejected() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("expose", "httproute")))
                .hasMessageContaining("不支持的暴露方式");
        Map<String, Object> worker = svc("expose", "nodeport");
        worker.remove("port");
        assertThatThrownBy(() -> AppServiceDesired.normalize(worker)).hasMessageContaining("后台进程");
    }

    // ---------- otel / mesh / HPA（2026-11-07） ----------

    @Test
    void otelNormalizesAndRejectsUnknownField() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("otel",
                Map.of("language", "java", "foo", 1))))
                .hasMessageContaining("foo");
        // 只选语言（等应用级链路追踪生效）也存
        assertThat(AppServiceDesired.normalize(svc("otel", Map.of("language", "java"))).get("otel"))
                .isEqualTo(Map.of("language", "java", "logs", false));
        assertThat(AppServiceDesired.normalize(svc("otel",
                Map.of("language", "python", "logs", true))).get("otel"))
                .isEqualTo(Map.of("language", "python", "logs", true, "logMode", "app"));
        assertThat(AppServiceDesired.normalize(svc("otel", Map.of("logs", false))))
                .doesNotContainKey("otel");
    }

    @Test
    void tracingAndSamplingAreAppLevel() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("otel",
                Map.of("language", "java", "tracing", true))))
                .hasMessageContaining("应用级");
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("otel",
                Map.of("language", "java", "sampling", 20))))
                .hasMessageContaining("应用级");
    }

    @Test
    void otelAgentRequiresLanguage() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("otel", Map.of("logs", true))))
                .hasMessageContaining("语言");
        Map<String, Object> file = AppServiceDesired.normalize(svc("otel",
                Map.of("logs", true, "logMode", "file", "logFile", "/var/log/nginx/access.log")));
        assertThat(file).containsKey("otel");
    }

    @Test
    void otelLogDirMustNotCollideWithDataMount() {
        Map<String, Object> otel = Map.of("logs", true, "logMode", "file", "logFile", "/data/app.log");
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("persistenceEnabled", true, "otel", otel)))
                .hasMessageContaining("日志目录");
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("persistenceEnabled", true, "mountPath", "/var/lib/app",
                "otel", Map.of("logs", true, "logMode", "file", "logFile", "/var/lib/app/x.log"))))
                .hasMessageContaining("日志目录");
        // 数据卷之内的子目录可以（嵌套挂载合法）；没开持久化时 /data 也可以
        assertThat(AppServiceDesired.normalize(svc("persistenceEnabled", true,
                "otel", Map.of("logs", true, "logMode", "file", "logFile", "/data/logs/app.log")))).containsKey("otel");
        assertThat(AppServiceDesired.normalize(svc("otel", otel))).containsKey("otel");
    }

    @Test
    void otelFileModeRequiresFilePath() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("otel",
                Map.of("logs", true, "logMode", "file", "logFile", "/var/log/nginx/"))))
                .hasMessageContaining("日志文件");
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("otel",
                Map.of("logs", true, "logMode", "file", "logFile", "access.log"))))
                .hasMessageContaining("日志文件");
    }

    @Test
    void otelReservedEnvRejected() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc(
                "env", List.of(Map.of("name", "OTEL_SERVICE_NAME", "value", "x")),
                "otel", Map.of("language", "java"))))
                .hasMessageContaining("OTEL_SERVICE_NAME");
        // 没接入时用户可以自己写
        assertThat(AppServiceDesired.normalize(svc(
                "env", List.of(Map.of("name", "OTEL_SERVICE_NAME", "value", "x"))))).isNotNull();
    }

    @Test
    void meshIsAppLevel() {
        assertThatThrownBy(() -> AppServiceDesired.normalize(svc("mesh", Map.of("dataplaneMode", "ambient"))))
                .hasMessageContaining("应用级");
    }

    @Test
    void targetMemoryIsKept() {
        assertThat(AppServiceDesired.normalize(svc("autoscalingEnabled", true, "targetMemory", 70)))
                .containsEntry("targetMemory", 70);
    }

    @Test
    void validateHpaChangeMinMax() {
        Map<String, Object> after = svc("autoscalingEnabled", true, "minReplicas", 5, "maxReplicas", 2);
        assertThatThrownBy(() -> AppServiceDesired.validateHpaChange(null, after))
                .hasMessageContaining("副本");
    }

    @Test
    void unrelatedSaveSkipsHpaChecks() {
        Map<String, Object> before = svc("autoscalingEnabled", true, "minReplicas", 5, "maxReplicas", 2);
        Map<String, Object> after = new LinkedHashMap<>(before);
        after.put("imageTag", "1.28");
        AppServiceDesired.validateHpaChange(before, after);
    }

    @Test
    void gatewayExposeNeedsPortAndNoNodePort() {
        assertThat(AppServiceDesired.normalize(svc("expose", "gateway-tcp")).get("expose")).isEqualTo("gateway-tcp");
        assertThat(AppServiceDesired.normalize(svc("expose", "Gateway-HTTP")).get("expose")).isEqualTo("gateway-http");
        Assertions.assertThatThrownBy(() ->
                        AppServiceDesired.normalize(svc("expose", "gateway-http", "nodePort", 30001)))
                .hasMessageContaining("NodePort");
        Map<String, Object> worker = svc("expose", "gateway-http");
        worker.remove("port");
        Assertions.assertThatThrownBy(() -> AppServiceDesired.normalize(worker))
                .hasMessageContaining("端口");
        Assertions.assertThatThrownBy(() -> AppServiceDesired.normalize(svc("expose", "lb")))
                .hasMessageContaining("网关 HTTP");
    }

    @Test
    void gatewayProtocolOfDesired() {
        assertThat(AppServiceDesired.gatewayProtocol(Map.of("expose", "gateway-http"))).isEqualTo("HTTP");
        assertThat(AppServiceDesired.gatewayProtocol(Map.of("expose", "gateway-tcp"))).isEqualTo("TCP");
        assertThat(AppServiceDesired.gatewayProtocol(Map.of("expose", "nodeport"))).isNull();
        assertThat(AppServiceDesired.gatewayProtocol(null)).isNull();
    }

    @Test
    void probeTypeTcpIsKeptAndHttpIsTheDefault() {
        Map<String, Object> tcp = base();
        tcp.put("probeType", "TCP");
        assertThat(AppServiceDesired.normalize(tcp)).containsEntry("probeType", "tcp");

        Map<String, Object> http = base();
        http.put("probeType", "http");
        // 缺省不存：旧数据没有这个键，存了 "http" 会让所有服务变成待发布改动
        assertThat(AppServiceDesired.normalize(http)).doesNotContainKey("probeType");

        Map<String, Object> bad = base();
        bad.put("probeType", "grpc");
        rejects(bad).hasMessageContaining("探针类型");
    }

    @Test
    void serviceProtocol() {
        assertThat(AppServiceDesired.serviceProtocol(Map.of("expose", "gateway-tcp"))).isEqualTo("TCP");
        assertThat(AppServiceDesired.serviceProtocol(Map.of("probeType", "tcp"))).isEqualTo("TCP");
        assertThat(AppServiceDesired.serviceProtocol(Map.of("expose", "gateway-http"))).isEqualTo("HTTP");
        assertThat(AppServiceDesired.serviceProtocol(Map.of("port", 8080))).isEqualTo("HTTP");
        assertThat(AppServiceDesired.serviceProtocol(null)).isEqualTo("HTTP");
    }

    // ---------- 调度与挂载（2026-11-09） ----------

    @Test
    @SuppressWarnings("unchecked")
    void schedulingBlocksAreKeptAndEmptyOnesDropped() {
        Map<String, Object> d = base();
        d.put("nodeSelector", Map.of("disktype", "ssd"));
        d.put("tolerations", List.of(Map.of("key", "dedicated", "operator", "Exists", "effect", "NoSchedule")));
        d.put("affinity", Map.of("nodeAffinity", Map.of()));
        Map<String, Object> out = AppServiceDesired.normalize(d);

        assertThat(out.get("nodeSelector")).isEqualTo(Map.of("disktype", "ssd"));
        assertThat((List<Object>) out.get("tolerations")).containsExactly(
                Map.of("key", "dedicated", "operator", "Exists", "effect", "NoSchedule"));
        assertThat((Map<String, Object>) out.get("affinity")).containsKey("nodeAffinity");

        // 空对象 / 空列表不存：否则「没有这个键」和「空」会变成待发布改动
        Map<String, Object> empty = base();
        empty.put("nodeSelector", Map.of());
        empty.put("tolerations", List.of());
        empty.put("affinity", Map.of());
        empty.put("volumes", List.of());
        assertThat(AppServiceDesired.normalize(empty))
                .doesNotContainKeys("nodeSelector", "tolerations", "affinity", "volumes");
    }

    @Test
    @SuppressWarnings("unchecked")
    void tolerateAllRowIsAccepted() {
        // 前端「加一行容忍、把 operator 改成 Exists」发出的就是这一行：空 key / 空 value / 空 effect
        Map<String, Object> d = base();
        d.put("tolerations", List.of(Map.of("key", "", "operator", "Exists", "value", "", "effect", "")));
        Map<String, Object> out = AppServiceDesired.normalize(d);

        assertThat((List<Object>) out.get("tolerations")).containsExactly(Map.of("key", "", "operator", "Exists"));
    }

    @Test
    void badSchedulingEntriesAreRejected() {
        Map<String, Object> badKey = base();
        badKey.put("nodeSelector", Map.of("bad key", "x"));
        rejects(badKey).hasMessageContaining("标签名不合法");

        Map<String, Object> noKey = base();
        noKey.put("tolerations", List.of(Map.of("operator", "Equal", "value", "x")));
        rejects(noKey).hasMessageContaining("必须填 key");

        Map<String, Object> existsValue = base();
        existsValue.put("tolerations", List.of(Map.of("key", "k", "operator", "Exists", "value", "x")));
        rejects(existsValue).hasMessageContaining("不能填 value");

        Map<String, Object> seconds = base();
        seconds.put("tolerations", List.of(Map.of("key", "k", "tolerationSeconds", 30)));
        rejects(seconds).hasMessageContaining("NoExecute");

        Map<String, Object> affinity = base();
        affinity.put("affinity", Map.of("podSpec", Map.of()));
        rejects(affinity).hasMessageContaining("亲和性只允许");
    }

    @Test
    @SuppressWarnings("unchecked")
    void volumesNormalizeWithDefaults() {
        Map<String, Object> d = base();
        d.put("volumes", List.of(
                Map.of("name", "cache", "type", "emptyDir",
                        "emptyDir", Map.of("medium", "Memory", "sizeLimit", 1073741824L)),
                Map.of("name", "cfg", "type", "configMap", "configMap", Map.of("name", "my-cm")),
                Map.of("name", "host", "type", "hostPath",
                        "hostPath", Map.of("path", "/var/log", "type", "Directory"))));
        d.put("volumeMounts", List.of(
                Map.of("name", "cache", "mountPath", "/cache"),
                Map.of("name", "cfg", "mountPath", "/etc/extra", "readOnly", true, "subPath", "a/b"),
                Map.of("name", "host", "mountPath", "/hostlog")));
        Map<String, Object> out = AppServiceDesired.normalize(d);

        List<Map<String, Object>> volumes = (List<Map<String, Object>>) out.get("volumes");
        assertThat(volumes).hasSize(3);
        assertThat((Map<String, Object>) volumes.get(0).get("emptyDir"))
                .containsEntry("medium", "Memory").containsEntry("sizeLimit", 1073741824L);
        assertThat((Map<String, Object>) volumes.get(1).get("configMap")).containsEntry("name", "my-cm");
        assertThat((Map<String, Object>) volumes.get(2).get("hostPath"))
                .containsEntry("path", "/var/log").containsEntry("type", "Directory");

        List<Map<String, Object>> mounts = (List<Map<String, Object>>) out.get("volumeMounts");
        assertThat(mounts).hasSize(3);
        assertThat(mounts.get(0)).containsEntry("readOnly", false).doesNotContainKey("subPath");
        assertThat(mounts.get(1)).containsEntry("readOnly", true).containsEntry("subPath", "a/b");
        assertThat(AppServiceDesired.usesRestrictedVolume(out)).isTrue();
        assertThat(AppServiceDesired.usesRestrictedVolume(base())).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"configMap,name", "secret,secretName", "persistentVolumeClaim,claimName"})
    void volumeReferencesOnlyAcceptPreviouslyRetainedCopySlots(String type, String field) {
        Map<String, Object> desired = base();
        String slot = "@copy-data";
        Map<String, Object> volume = Map.of("name", "data", "type", type, type, Map.of(field, slot));
        desired.put("volumes", List.of(volume));

        // 同一占位符在新建时非法，编辑时允许保留原配置中已有的值。
        rejects(desired).hasMessageContaining("不合法").hasMessageContaining(slot);
        assertThat(AppServiceDesired.normalize(desired, Set.of(slot))).containsEntry("volumes", List.of(volume));
    }

    @ParameterizedTest
    @CsvSource({"projected,sources,投影来源", "downwardAPI,items,文件项"})
    void volumeEntriesRequireANonEmptyListAndKeepNumericDefaultMode(String type, String field, String label) {
        Map<String, Object> desired = base();
        Map<String, Object> source = new LinkedHashMap<>();
        desired.put("volumes", List.of(Map.of("name", "data", "type", type, type, source)));
        source.put(field, List.of());
        rejects(desired).hasMessage("卷 data 的 " + type + " 至少需要一个" + label);

        // projected 的每行声明一种投影来源，独立 downwardAPI 卷仍沿用原文件列表。
        List<?> entries = "projected".equals(type)
                ? List.of(Map.of("configMap", Map.of("name", "cfg"))) : List.of(Map.of("path", "metadata"));
        source.put(field, entries);
        source.put("defaultMode", 420L);
        assertThat(AppServiceDesired.normalize(desired)).containsEntry("volumes", List.of(
                Map.of("name", "data", "type", type, type, Map.of("defaultMode", 420, field, entries))));
        source.put("defaultMode", "420");
        if ("projected".equals(type)) {
            rejects(desired).hasMessageContaining("defaultMode");
            return;
        }
        // 只有投影卷收紧权限输入，独立 downwardAPI 卷继续省略非数值权限。
        assertThat(AppServiceDesired.normalize(desired)).containsEntry("volumes", List.of(
                Map.of("name", "data", "type", type, type, Map.of(field, entries))));
    }

    @Test
    void badVolumesAreRejected() {
        Map<String, Object> badName = base();
        badName.put("volumes", List.of(Map.of("name", "Bad_Name", "type", "emptyDir")));
        rejects(badName).hasMessageContaining("卷名");

        Map<String, Object> badType = base();
        badType.put("volumes", List.of(Map.of("name", "v", "type", "tmpfs")));
        rejects(badType).hasMessageContaining("不支持的卷类型");

        Map<String, Object> noConfigMapName = base();
        noConfigMapName.put("volumes", List.of(Map.of("name", "v", "type", "configMap",
                "configMap", Map.of())));
        rejects(noConfigMapName).hasMessageContaining("name 不合法");

        Map<String, Object> relativeHostPath = base();
        relativeHostPath.put("volumes", List.of(Map.of("name", "v", "type", "hostPath",
                "hostPath", Map.of("path", "var/log"))));
        rejects(relativeHostPath).hasMessageContaining("绝对路径");

        Map<String, Object> unknownMount = base();
        unknownMount.put("volumes", List.of(Map.of("name", "v", "type", "emptyDir", "emptyDir", Map.of())));
        unknownMount.put("volumeMounts", List.of(Map.of("name", "other", "mountPath", "/x")));
        rejects(unknownMount).hasMessageContaining("不存在的卷");

        Map<String, Object> duplicateMount = base();
        duplicateMount.put("volumes", List.of(
                Map.of("name", "a", "type", "emptyDir", "emptyDir", Map.of()),
                Map.of("name", "b", "type", "emptyDir", "emptyDir", Map.of())));
        duplicateMount.put("volumeMounts", List.of(
                Map.of("name", "a", "mountPath", "/x"),
                Map.of("name", "b", "mountPath", "/x")));
        rejects(duplicateMount).hasMessageContaining("互相覆盖");

        Map<String, Object> dataClash = base();
        dataClash.put("persistenceEnabled", true);
        dataClash.put("mountPath", "/data");
        dataClash.put("volumes", List.of(Map.of("name", "v", "type", "emptyDir", "emptyDir", Map.of())));
        dataClash.put("volumeMounts", List.of(Map.of("name", "v", "mountPath", "/data/x")));
        rejects(dataClash).hasMessageContaining("持久化数据卷");
    }

    @Test
    void configFileInsideAMountedVolumeIsRejected() {
        Map<String, Object> d = withFiles(file("/etc/app/app.yaml", "a: 1"));
        d.put("volumes", List.of(Map.of("name", "v", "type", "emptyDir", "emptyDir", Map.of())));
        d.put("volumeMounts", List.of(Map.of("name", "v", "mountPath", "/etc/app")));
        rejects(d).hasMessageContaining("配置文件");
    }
}

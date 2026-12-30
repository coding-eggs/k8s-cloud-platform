package com.coding.k8sserver.components;

import com.coding.common.models.image.ImageMirroring;
import com.coding.k8sserver.middleware.MiddlewareOperatorCatalog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 护栏（真渲染）：把每份内置 chart 用 {@link ChartImageOverlay} 生成的 overlay 交给 helm，
 * 检查渲染出来的每一个 {@code image:} 都落在平台 Harbor 上。
 *
 * <p>为什么不能只做「values 里扫一遍」：镜像并不总是 values 里的一个字符串 ——
 * 有的在子 chart 的 values 里（overlay 不覆盖就是漏），有的在模板里用 registry/repository/name
 * 拼出来（扫 values 根本看不见），有的把 registry 与 image 写成兄弟键（只改一个就拼出两层前缀）。
 * 只有真渲染一次，才知道 Pod 最后会去哪个仓库拉。
 *
 * <p>harbor 组件本身排除（永远官方）。{@code auto} 是 Istio 的哨兵值、
 * {@code busybox:1.28} 是注入模板里的样例内容，都不会真被拉取。
 */
class ChartImageRenderGuardTest {

    private static final Path CHARTS = Path.of("src/main/resources/charts");
    private static final YAMLMapper YAML = YAMLMapper.builder().build();
    private static final String HOST = "harbor.ackcp.cloud";
    private static final Pattern IMAGE =
            Pattern.compile("^\\s*-?\\s*image:\\s*[\"']?([^\\s\"']+)[\"']?\\s*$");
    private static final List<String> NOT_PULLED = List.of("auto", "busybox:1.28");

    @ParameterizedTest
    @CsvSource({"'',''", "harbor.test,''", "harbor.test:8443,team"})
    void otelOperatorAndBothCollectorsUseTheSameContribImage(String host, String project) throws Exception {
        assumeTrue(helmAvailable());
        Path chart = CHARTS.resolve("components/otel-operator/0.126.0/chart");
        String repo = "ghcr.io/open-telemetry/opentelemetry-collector-releases/opentelemetry-collector-contrib";
        String upstream = repo + ":0.161.0";
        List<Map<String, Object>> collectors = Stream.of("deployment", "sidecar").map(mode -> Map.of(
                "apiVersion", "opentelemetry.io/v1beta1", "kind", "OpenTelemetryCollector",
                "metadata", Map.of("name", mode), "spec", Map.of("mode", mode, "image", upstream))).toList();
        Map<String, Object> contract = Map.of("manager", Map.of("collectorImage", Map.of(
                "repository", repo, "tag", "0.161.0")), "extraObjects", collectors);
        Map<String, Object> values = ChartImageOverlay.forRelease(chart, "otel-operator", contract, host, project);
        String yaml = render(chart, values);
        String expected = host.isEmpty() ? upstream : host + (project.isEmpty() ? "/" : "/" + project + "/") + upstream;
        assertThat(yaml).contains("--collector-image=" + expected);
        List<String> images = new ArrayList<>();
        for (String doc : yaml.split("(?m)^---[ \t]*$")) {
            if (doc.isBlank()) {
                continue;
            }
            JsonNode cr = YAML.readTree(doc);
            if ("OpenTelemetryCollector".equals(cr.path("kind").asString(""))) {
                images.add(cr.at("/spec/image").asString());
            }
        }
        assertThat(images).containsExactly(expected, expected);
        assertThat(contract.toString()).doesNotContain("harbor.test");
    }

    @ParameterizedTest
    @CsvSource({"'',''", "harbor.test,''", "harbor.test:8443,team"})
    void tektonRuntimeAndControllerFlagsFollowTheSelectedRegistry(String host, String project) throws Exception {
        assumeTrue(helmAvailable());
        Path chart = CHARTS.resolve("components/tekton-operator/0.81.2/chart");
        String yaml = render(chart, ChartImageOverlay.of(chart, host, project),
                "--show-only", "templates/deployment.yaml");
        Map<String, String> env = new LinkedHashMap<>();
        for (String doc : yaml.split("(?m)^---[ \t]*$")) {
            if (doc.isBlank()) {
                continue;
            }
            for (JsonNode container : YAML.readTree(doc).at("/spec/template/spec/containers")) {
                if (!"tekton-operator-lifecycle".equals(container.path("name").asString())) {
                    continue;
                }
                for (JsonNode entry : container.path("env")) {
                    String key = entry.path("name").asString();
                    assertThat(env.put(key, entry.path("value").asString(""))).as(key).isNull();
                }
            }
        }
        String prefix = host.isEmpty() ? "" : host + (project.isEmpty() ? "/" : "/" + project + "/");
        assertThat(env.get("IMAGE_PIPELINES_PROXY")).startsWith(prefix + "ghcr.io/tektoncd/operator/proxy-webhook-")
                .endsWith(":v0.81.2");
        JsonNode images = YAML.readTree(Files.readString(chart.resolve("harbor-images.json")));
        assertThat(images.size()).isEqualTo(23);
        if (host.isEmpty()) {
            assertThat(env).doesNotContainKey("TEKTON_REGISTRY_OVERRIDE");
            for (Map.Entry<String, JsonNode> image : images.properties()) {
                assertThat(env).doesNotContainKey(image.getKey());
            }
            return;
        }
        assertThat(env).containsEntry("TEKTON_REGISTRY_OVERRIDE", host)
                .containsKeys("IMAGE_PIPELINES_TEKTON_PIPELINES_CONTROLLER", "IMAGE_PIPELINES_CONTROLLER",
                        "IMAGE_PIPELINES_WEBHOOK", "IMAGE_PIPELINES_TEKTON_EVENTS_CONTROLLER",
                        "IMAGE_PIPELINES_ARG__ENTRYPOINT_IMAGE", "IMAGE_PIPELINES_ARG__NOP_IMAGE",
                        "IMAGE_PIPELINES_ARG__SIDECARLOGRESULTS_IMAGE", "IMAGE_PIPELINES_ARG__WORKINGDIRINIT_IMAGE",
                        "IMAGE_PIPELINES_ARG__SHELL_IMAGE", "IMAGE_PIPELINES_ARG__SHELL_IMAGE_WIN");
        for (Map.Entry<String, JsonNode> image : images.properties()) {
            assertThat(env).containsEntry(image.getKey(), prefix + image.getValue().asString());
        }
    }

    @Test
    void renderedManifestsPullOnlyFromThePlatformHarbor() throws Exception {
        assumeTrue(helmAvailable(), "本机没有 helm，跳过渲染护栏");

        List<String> problems = new ArrayList<>();
        List<String> rendered = new ArrayList<>();
        int[] seen = {0};
        List<Path> charts = chartDirs();

        assertThat(charts).as("内置 chart 数量").hasSizeGreaterThan(20);

        for (Path chartDir : charts) {
            String name = CHARTS.relativize(chartDir).toString().replace('\\', '/');
            Map<String, Object> overlay = ChartImageOverlay.of(chartDir, HOST, "");
            if (name.startsWith("components/gpu-operator/")) {
                overlay = ChartImageOverlay.merge(overlay, draValues(true,true));
            }
            String stdout = render(chartDir, overlay);
            Collection<String> images = name.startsWith("components/gpu-operator/")
                    ? gpuRender(stdout).images().values()
                    : stdout.lines().map(IMAGE::matcher).filter(Matcher::matches).map(m -> m.group(1)).toList();
            for (String image : images) {
                if (image.startsWith("{") || image.contains("{{") || NOT_PULLED.contains(image)) {
                    continue;
                }
                seen[0]++;
                rendered.add(name + "\t" + image);
                if (!image.startsWith(HOST + "/")) {
                    problems.add(name + " -> " + image);
                    continue;
                }
                // docker.io 的官方命名空间只有**一段**：`…/docker.io/library/x/y` 一定是拼错的
                // （Istio 的 hub 是路径前缀，被当成完整镜像解析就会补出 library/，
                // 最终变成 …/docker.io/library/istio/pilot:1.31.3）。2026-10-29 真集群撞到：
                // 前缀检查抓不到它 —— 它确实以 Harbor 开头，只是那个路径不存在。
                int lib = image.indexOf("/docker.io/library/");
                if (lib >= 0 && image.indexOf('/', lib + "/docker.io/library/".length()) > 0) {
                    problems.add(name + " -> " + image + "（library 下还有多段）");
                }
            }
        }

        // 排查用：把渲染出的镜像落一份清单（配合 Harbor 侧核对「这个路径到底存不存在」——
        // 前缀检查只能证明「以 Harbor 开头」，证明不了那个仓库真的搬进来了）
        String dump = System.getenv("IMAGE_GUARD_DUMP");
        if (dump != null && !dump.isBlank()) {
            Files.write(Path.of(dump), rendered);
        }

        assertThat(problems).as("PLATFORM 模式下仍会从上游拉的镜像").isEmpty();
        assertThat(seen[0]).as("至少渲染出几十个镜像（防「一个都没匹配到」的假通过）")
                .isGreaterThan(30);
    }

    private static Map<String,Object> draValues(boolean driver, boolean nfd) {
        return Map.of("gpuCluster", Map.of("deployCR", true), "clusterPolicy", Map.of("deployCR", false),
                "driver", Map.of("enabled",driver,"nvidiaDriverCRD",Map.of("enabled",true)),
                "nfd", Map.of("enabled",nfd),"draDriver",Map.of("computeDomains",Map.of("enabled",false)));
    }

    @ParameterizedTest
    @CsvSource({
            "PLATFORM, true, true",
            "PLATFORM, false, true",
            "PLATFORM, true, false",
            "OFFICIAL, false, true"
    })
    void gpuOperatorImagesFollowTheSelectedSource(String source, boolean driver, boolean nfd)
            throws Exception {
        assumeTrue(helmAvailable(), "本机没有 helm，跳过渲染护栏");
        Path chart = CHARTS.resolve("components/gpu-operator/v26.7.3/chart");
        String host = "PLATFORM".equals(source) ? HOST : "";
        String prefix = host.isEmpty() ? "" : host + "/";
        Map<String, Object> values = ChartImageOverlay.merge(ChartImageOverlay.of(chart, host, ""), ChartImageOverlay.merge(
                draValues(driver,nfd),Map.of("operator", Map.of("cleanupCRD", true))));
        String output = render(chart, values, "--is-upgrade", "--api-versions", "nfd.k8s-sigs.io/v1alpha1/NodeFeatureRule");
        GpuRender result = gpuRender(output);
        Map<String, String> refs = result.images();

        String operator = prefix + "nvcr.io/nvidia/gpu-operator:v26.7.3";
        String manager = prefix + "nvcr.io/nvidia/cloud-native/k8s-driver-manager:v0.12.1";
        String plugin = prefix + "nvcr.io/nvidia/dra-driver-nvidia-gpu:v0.5.1";
        assertThat(refs).containsEntry("gpu-operator/gpu-operator", operator)
                .containsEntry("gpu-operator-upgrade-crd/upgrade-crd", operator)
                .containsEntry("gpu-operator-cleanup-crd/cleanup-crd", operator)
                .containsEntry("gpu-operator-cleanup-gpucluster/cleanup-gpucluster", operator)
                .containsEntry("VALIDATOR_IMAGE", operator).containsEntry("DRIVER_MANAGER_IMAGE", manager)
                .containsEntry("policy.draDriver", plugin)
                .containsEntry("policy.dcgmExporter", prefix + "nvcr.io/nvidia/k8s/dcgm-exporter:4.7.0-4.9.0-distroless");
        assertThat(output).doesNotContain("kind: ClusterPolicy");
        assertThat(refs.containsKey("driver")).isEqualTo(driver);
        if (driver) {
            assertThat(refs).containsEntry("driver", prefix+"nvcr.io/nvidia/driver:595.91.07")
                    .containsEntry("driver.manager",manager);
        }
        for (String suffix : List.of("worker/worker", "master/master", "gc/gc", "prune/nfd-master")) {
            String name = "t-node-feature-discovery-" + suffix;
            if (nfd) {
                assertThat(refs).containsEntry(name, prefix + "registry.k8s.io/nfd/node-feature-discovery:v0.20.1");
            } else {
                assertThat(refs).doesNotContainKey(name);
            }
        }
        if (host.isEmpty()) {
            assertThat(output).doesNotContain(HOST, "platform-wsl-dra-kubelet-plugin");
        } else {
            assertThat(refs.get("platform-wsl-dra-kubelet-plugin/gpus"))
                    .matches(HOST + "/platform/dra-driver-nvidia-gpu:v0.5.1-wsl.1@sha256:[0-9a-f]{64}");
            assertThat(output).contains("kind: NodeFeatureRule", "feature: kernel.version",
                    "microsoft-standard-wsl2", "nvidia.com/gpu.deploy.dra-driver: \"false\"",
                    "feature.node.kubernetes.io/platform-wsl2: \"true\"", "WSL_SINGLE_GPU_TEST");
        }
    }

    @Test
    void wslDraNeverRequiresAnAbsentExternalNfdOrOverridesTheNativeDriver() throws Exception {
        assumeTrue(helmAvailable());
        Path chart = CHARTS.resolve("components/gpu-operator/v26.7.3/chart");
        Map<String, Object> registry = ChartImageOverlay.of(chart, "mirror.test:8443", "team");
        Map<String, Object> values = ChartImageOverlay.merge(registry, draValues(true, false));
        String nativeOnly = render(chart, values);
        assertThat(nativeOnly).doesNotContain("platform-wsl-dra-kubelet-plugin");
        Map<String, Object> withNfd = ChartImageOverlay.merge(registry, draValues(true, true));
        Map<String, String> mixed = gpuRender(render(chart, withNfd)).images();
        assertThat(mixed.get("platform-wsl-dra-kubelet-plugin/gpus"))
                .startsWith("mirror.test:8443/platform/dra-driver-nvidia-gpu:v0.5.1-wsl.1@sha256:");
        assertThat(mixed.get("policy.draDriver")).isEqualTo(gpuRender(nativeOnly).images().get("policy.draDriver"));
        assertThat(render(chart, ChartImageOverlay.merge(withNfd, Map.of("wslDra", Map.of("enabled", false)))))
                .doesNotContain("platform-wsl-dra-kubelet-plugin");
    }

    @ParameterizedTest
    @CsvSource({"false, None", "true, Webhook"})
    void milvusConversionMatchesWebhookService(boolean enabled, String strategy) throws Exception {
        assumeTrue(helmAvailable(), "本机没有 helm，跳过渲染检查");
        MiddlewareOperatorCatalog.Entry entry = new MiddlewareOperatorCatalog().require("milvus");
        Path chart = CHARTS.resolve("middleware/milvus").resolve(entry.chartVersion()).resolve("chart");
        String output = render(chart, Map.of("enableWebhook", enabled, "installCRDs", true), "--is-upgrade");
        Map<String, JsonNode> crds = new LinkedHashMap<>();
        List<String> services = new ArrayList<>();
        for (String doc : output.split("(?m)^---[ \t]*$")) {
            if (doc.isBlank()) {
                continue;
            }
            JsonNode obj = YAML.readTree(doc);
            String name = obj.at("/metadata/name").asString("");
            switch (obj.path("kind").asString("")) {
                case "CustomResourceDefinition" -> crds.put(name, obj);
                case "Service" -> services.add(name);
            }
        }
        assertThat(crds.keySet()).containsExactlyInAnyOrderElementsOf(entry.requiredCrds());
        for (JsonNode crd : crds.values()) {
            assertThat(crd.at("/metadata/annotations").has("cert-manager.io/inject-ca-from")).isEqualTo(enabled);
        }
        JsonNode milvus = crds.get("milvuses.milvus.io").path("spec");
        List<String> served = new ArrayList<>();
        List<String> stored = new ArrayList<>();
        for (JsonNode version : milvus.path("versions")) {
            if (version.path("served").asBoolean()) {
                served.add(version.path("name").asString());
            }
            if (version.path("storage").asBoolean()) {
                stored.add(version.path("name").asString());
            }
        }
        assertThat(stored).containsExactly("v1beta1");
        assertThat(served).containsExactlyInAnyOrderElementsOf(
                enabled ? List.of("v1alpha1", "v1beta1") : List.of("v1beta1"));
        JsonNode conversion = milvus.path("conversion");
        assertThat(conversion.path("strategy").asString()).isEqualTo(strategy);
        if (enabled) {
            JsonNode service = conversion.at("/webhook/clientConfig/service");
            assertThat(services).contains(service.path("name").asString());
            assertThat(service.path("namespace").asString()).isEqualTo("t-check");
            assertThat(service.path("path").asString()).isEqualTo("/convert");
        } else {
            assertThat(conversion.has("webhook")).isFalse();
            assertThat(services).noneMatch(name -> name.endsWith("-webhook-service"));
        }
    }

    /**
     * 汇集 GPU 模板渲染出的镜像引用与策略配置。
     *
     * @param images 渲染出的镜像引用
     * @param policy GPUCluster 的 spec 配置
     */
    private record GpuRender(Map<String, String> images, JsonNode policy) {}

    /** GPUCluster 的 image 是仓库下的短名。控制器与钩子通过 Pod 模板和环境变量引用完整镜像。 */
    private static GpuRender gpuRender(String output) {
        JsonNode policy = null;
        Map<String, String> refs = new LinkedHashMap<>();
        for (String doc : output.split("(?m)^---[ \t]*$")) {
            if (doc.isBlank()) {
                continue;
            }
            JsonNode resource = YAML.readTree(doc);
            if ("GPUCluster".equals(resource.path("kind").asString(""))) {
                policy = resource.path("spec");
                collectPolicyImages(policy, "policy", refs);
                continue;
            }
            if ("NVIDIADriver".equals(resource.path("kind").asString(""))) {
                collectPolicyImages(resource.path("spec"), "driver", refs);
            }
            String name = resource.path("metadata").path("name").asString("");
            JsonNode pod = resource.path("spec").path("template").path("spec");
            for (String section : List.of("initContainers", "containers")) {
                for (JsonNode container : pod.path(section)) {
                    refs.put(name + "/" + container.path("name").asString(), container.path("image").asString());
                    for (JsonNode env : container.path("env")) {
                        String key = env.path("name").asString();
                        if (key.endsWith("_IMAGE")) {
                            refs.put(key, env.path("value").asString());
                        }
                    }
                }
            }
        }
        assertThat(policy).as("GPUCluster.spec").isNotNull();
        return new GpuRender(refs, policy);
    }

    private static void collectPolicyImages(JsonNode node, String path, Map<String, String> refs) {
        if (node.has("image") && node.path("enabled").asBoolean(true)) {
            refs.put(path, node.path("repository").asString("") + "/" + node.path("image").asString()
                    + ":" + node.path("version").asString(""));
        }
        for (Map.Entry<String, JsonNode> entry : node.properties()) {
            if (entry.getValue().isObject()) {
                collectPolicyImages(entry.getValue(), path + "." + entry.getKey(), refs);
            }
        }
    }

    /** 实际渲染引导和完整发布。只给已安装对象补注解无法保护 Helm 保存的旧清单。 */
    @ParameterizedTest
    @CsvSource({"tekton-operator,0.81.2,13,false", "tekton-operator,0.81.2,13,true",
            "otel-operator,0.126.0,4,false", "otel-operator,0.126.0,4,true"})
    void operatorCrdsAreRetainedInBothPasses(String code, String version, int count, boolean second) throws Exception {
        assumeTrue(helmAvailable(), "需要 Helm 离线渲染内置 Chart");
        Path chart = CHARTS.resolve("components/" + code + "/" + version + "/chart");
        boolean tekton = "tekton-operator".equals(code);
        Map<String, Object> values = new LinkedHashMap<>();
        if (tekton) {
            values.put("installCRDs", true);
            values.put("operator", Map.of("autoInstallComponents", false));
        } else {
            values.put("crds", Map.of("annotations", Map.of("helm.sh/resource-policy", "keep")));
        }
        if (second) {
            values.put("extraObjects", List.of(Map.of("metadata", Map.of("name", "config"),
                    "apiVersion", tekton ? "operator.tekton.dev/v1alpha1" : "opentelemetry.io/v1alpha1",
                    "kind", tekton ? "TektonConfig" : "Instrumentation")));
        }
        String yaml = second ? render(chart, values, "--is-upgrade") : render(chart, values);
        List<String> retained = new ArrayList<>();
        for (String doc : yaml.split("(?m)^---[ \\t]*$")) {
            JsonNode resource = YAML.readTree(doc);
            if (resource != null && "CustomResourceDefinition".equals(resource.path("kind").asString(""))) {
                assertThat(resource.at("/metadata/annotations/helm.sh~1resource-policy").asString("")).isEqualTo("keep");
                retained.add(resource.at("/metadata/name").asString(""));
            }
        }
        assertThat(retained).hasSize(count).doesNotHaveDuplicates().doesNotContain("");
    }

    private static String render(Path chartDir, Map<String, Object> values, String... options) throws Exception {
        List<String> command = new ArrayList<>(List.of("helm", "template", "t",
                chartDir.toAbsolutePath().toString(), "--namespace", "t-check"));
        if (chartDir.toString().contains("gpu-operator")) {
            command.addAll(List.of("--api-versions","resource.k8s.io/v1/DeviceClass"));
        }
        if (!values.isEmpty()) {
            command.addAll(List.of("-f", "-"));
        }
        command.addAll(List.of(options));
        Process process = new ProcessBuilder(command).start();
        try (OutputStream stdin = process.getOutputStream()) {
            if (!values.isEmpty()) {
                stdin.write(YAML.writeValueAsString(values).getBytes(StandardCharsets.UTF_8));
            }
        }
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(180, TimeUnit.SECONDS)).as("helm 渲染超时：" + chartDir).isTrue();
        assertThat(process.exitValue()).as("helm 渲染失败 %s：%s", chartDir, stderr).isZero();
        return stdout;
    }

    /** 顶层 chart：{@code charts/<kind>/<name>/<version>/chart}，自举类与 harbor 自己排除 */
    private static List<Path> chartDirs() throws Exception {
        try (Stream<Path> files = Files.walk(CHARTS, 5)) {
            return files
                    .filter(p -> "Chart.yaml".equals(p.getFileName().toString()))
                    .map(Path::getParent)
                    .filter(p -> {
                        String path = CHARTS.relativize(p).toString().replace('\\', '/');
                        return path.split("/").length == 4
                                // harbor 永远官方；calico 是 CNI（自举），整份不改写
                                && !path.contains("/harbor/")
                                && !ImageMirroring.officialOnlyChart(path.split("/")[1]);
                    })
                    .sorted()
                    .toList();
        }
    }

    private static boolean helmAvailable() {
        try {
            Process p = new ProcessBuilder("helm", "version", "--short").start();
            p.getInputStream().readAllBytes();
            p.getErrorStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}

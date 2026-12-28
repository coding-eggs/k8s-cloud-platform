package com.coding.platformapi.components;

import com.coding.common.security.NamespaceOwnership;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OTel 采集栈的 CR 对象（S3.6 的 {@code extraObjects}）。
 *
 * <p>这里生成的是**第二遍 operator release** 要下发的对象：3 个 Instrumentation +
 * 网关和 sidecar 两个 Collector，以及网关只读权限和绑定。第一遍只装 CRD + operator（否则 Helm Build 阶段找不到 CRD）。
 *
 * <p>字符串里保留平台占位符（{@code ${temp...}}、{@code ${otel.*}}、{@code ${cluster.name}}），
 * 由 {@link ValueTemplate} 在落库前解析；collector 自己的 {@code ${env:...}} 含冒号，
 * 不会命中平台占位符正则，留给 collector 启动时展开。
 *
 * <p>{@code replicas} 必须是 **int**：ValueTemplate 只能产出字符串，而 CRD 的 replicas 是整数；
 * 所以它作为方法参数传入，不走占位符。
 */
public final class OtelObjects {

    public static final String NAMESPACE = "monitor";
    public static final String GATEWAY = "platform-otel-gateway";
    public static final String GATEWAY_SERVICE = "platform-otel-gateway-collector";
    /** 日志索引前缀：**固定值**（组件表单不再暴露）。日志查询中心按同一个常量裁剪按天索引。 */
    public static final String LOG_INDEX_PREFIX = "otel-logs";
    public static final String CONTRIB_IMAGE =
            "ghcr.io/open-telemetry/opentelemetry-collector-releases/opentelemetry-collector-contrib:0.161.0";

    // 两条管道都先清理上报属性，再按连接与 UID 补齐元数据，最后才允许批处理。
    private static final List<String> GATEWAY_PROCESSORS =
            List.of("memory_limiter", "resource", "k8sattributes", "batch");
    private static final String INSTRUMENTATION_ENDPOINT =
            "http://" + GATEWAY_SERVICE + "." + NAMESPACE + ".svc:4318";

    private OtelObjects() {
    }

    /**
     * collector gateway 的资源限制（表单可改）。默认值与原先写死的值一致，行为不变。
     *
     * @param cpuRequest CPU 请求量
     * @param memoryRequest 内存请求量
     * @param cpuLimit CPU 上限
     * @param memoryLimit 内存上限
     */
    public record GatewayResources(String cpuRequest, String memoryRequest,
                                   String cpuLimit, String memoryLimit) {
        public static final GatewayResources DEFAULT =
                new GatewayResources("200m", "256Mi", "1", "1Gi");
    }

    /** 使用默认网关资源和旧版 ES 自签证书配置生成第二遍发布的资源。 */
    public static List<Map<String, Object>> build(boolean logsEnabled, int gatewayReplicas,
                                                  String tempoTlsMode) {
        return build(logsEnabled, gatewayReplicas, tempoTlsMode, GatewayResources.DEFAULT, true);
    }

    /** 未传入 ES 证书选项的旧调用沿用原有自签证书配置。 */
    public static List<Map<String, Object>> build(boolean logsEnabled, int gatewayReplicas,
                                                  String tempoTlsMode, GatewayResources resources) {
        return build(logsEnabled, gatewayReplicas, tempoTlsMode, resources, true);
    }

    /**
     * 组装第二遍 Operator 发布所需的资源，两个导出器分别使用自己的传输设置。
     *
     * @param logsEnabled 是否启用日志管道、ES 导出器及其凭据引用
     * @param gatewayReplicas 网关副本数
     * @param tempoTlsMode Tempo 传输模式，未指定时使用明文
     * @param resources 网关请求量和上限，未指定时使用平台默认值
     * @param esInsecureSkipVerify 是否跳过 ES 证书校验，仅启用日志时生效
     * @return 三种探针配置、两个采集器和网关读取元数据所需的权限资源
     */
    public static List<Map<String, Object>> build(boolean logsEnabled, int gatewayReplicas,
                                                  String tempoTlsMode, GatewayResources resources,
                                                  boolean esInsecureSkipVerify) {
        GatewayResources limits = resources == null ? GatewayResources.DEFAULT : resources;
        // 三种注入模板常驻，集群日志开关只控制网关的日志管道和 ES 连接。
        List<Map<String, Object>> objects = new ArrayList<>(List.of(
                instrumentation("platform-instrumentation", true, false),
                instrumentation("platform-instrumentation-logs", false, true),
                instrumentation("platform-instrumentation-all", true, true),
                gateway(logsEnabled, gatewayReplicas, tempoTlsMode, limits, esInsecureSkipVerify),
                sidecar()));
        objects.addAll(gatewayRbac());
        return List.copyOf(objects);
    }

    /**
     * 文件日志的 per-Pod collector（批次二）。**只有工作负载显式开启文件日志时才被注入**
     * （注解 {@code sidecar.opentelemetry.io/inject}），CR 本身常驻无害。
     *
     * <p>卷名固定 {@code platform-otel-logs}：工作负载模板把日志文件的**父目录**挂到这个 emptyDir，
     * sidecar 只读挂到 {@code /var/log/app}；两边看到的是同一份文件。
     *
     * <p>采集的是**具体文件**而不是整个目录：include 从环境变量
     * {@code OTEL_FILELOG_INCLUDE} 取，值来自每个 Pod 自己的注解
     * {@code platform.coding/otel-log-file}（downward API 注入）。这样共享一个 CR
     * 也能让不同工作负载各采各的文件（支持 {@code access.log*} 这类 glob）。
     */
    private static Map<String, Object> sidecar() {
        Map<String, Object> config = Map.of(
                "receivers", Map.of("filelog", Map.of(
                        "include", List.of("${env:OTEL_FILELOG_INCLUDE}"),
                        "start_at", "end",
                        "include_file_path", true)),
                "processors", Map.of(
                        "resource", Map.of("attributes", List.of(
                                Map.of("key", "k8s.pod.name", "value", "${env:K8S_POD_NAME}",
                                        "action", "upsert"),
                                Map.of("key", "k8s.namespace.name", "value", "${env:K8S_NAMESPACE}",
                                        "action", "upsert"),
                                Map.of("key", "k8s.pod.uid", "value", "${env:K8S_POD_UID}",
                                        "action", "upsert"))),
                        // 不再在 sidecar 里跑 k8sattributes：sidecar 用 Pod 的 SA，未必有 list pods 权限；
                        // gateway 同时核对来源 IP 和 Pod UID 后，补齐工作负载与空间分配信息
                        "batch", Map.of("timeout", "5s")),
                "exporters", Map.of("otlp", Map.of(
                        "endpoint", GATEWAY_SERVICE + "." + NAMESPACE + ".svc:4317",
                        "tls", Map.of("insecure", true))),
                "service", Map.of("pipelines", Map.of("logs", Map.of(
                        "receivers", List.of("filelog"),
                        "processors", List.of("resource", "batch"),
                        "exporters", List.of("otlp")))));

        return Map.of(
                "apiVersion", "opentelemetry.io/v1beta1",
                "kind", "OpenTelemetryCollector",
                "metadata", Map.of("name", "platform-otel-sidecar", "namespace", NAMESPACE),
                "spec", Map.of(
                        "mode", "sidecar",
                        "image", CONTRIB_IMAGE,
                        "env", List.of(
                                Map.of("name", "K8S_POD_NAME", "valueFrom",
                                        Map.of("fieldRef", Map.of("fieldPath", "metadata.name"))),
                                Map.of("name", "K8S_NAMESPACE", "valueFrom",
                                        Map.of("fieldRef", Map.of("fieldPath", "metadata.namespace"))),
                                Map.of("name", "K8S_POD_UID", "valueFrom",
                                        Map.of("fieldRef", Map.of("fieldPath", "metadata.uid"))),
                                // 每 Pod 的具体日志文件（sidecar 视角：/var/log/app/<文件名>）；
                                // 只有平台写入的文件日志工作负载才有这个注解，注入与注解成对出现
                                Map.of("name", "OTEL_FILELOG_INCLUDE", "valueFrom",
                                        Map.of("fieldRef", Map.of("fieldPath",
                                                "metadata.annotations['platform.coding/otel-log-file']")))),
                        "volumeMounts", List.of(Map.of(
                                "name", "platform-otel-logs",
                                "mountPath", "/var/log/app",
                                "readOnly", true)),
                        "config", config));
    }

    private static Map<String, Object> instrumentation(String name, boolean tracing, boolean logs) {
        List<Map<String, Object>> env = new ArrayList<>();
        env.add(Map.of("name", "OTEL_EXPORTER_OTLP_PROTOCOL", "value", "http/protobuf"));
        // 指标不走 OTel（平台指标由 Prometheus/ServiceMonitor 负责）：显式关掉 SDK 的 metric exporter，
        // 否则 agent 会往 gateway 推指标、而 gateway 没有 metrics 管道，白费带宽还刷错误日志
        env.add(Map.of("name", "OTEL_METRICS_EXPORTER", "value", "none"));
        // Java 探针默认会导出日志。仅追踪时显式关闭，搭配文件日志边车也不会重复上报。
        env.add(Map.of("name", "OTEL_LOGS_EXPORTER", "value", logs ? "otlp" : "none"));

        Map<String, Object> spec = new LinkedHashMap<>();
        // 端点用 4318：Python 注入镜像只带 http/protobuf exporter；Java agent 同样支持
        spec.put("exporter", Map.of("endpoint", INSTRUMENTATION_ENDPOINT));
        spec.put("propagators", List.of("tracecontext", "baggage"));
        spec.put("env", env);
        spec.put("sampler", tracing
                ? Map.of("type", "parentbased_traceidratio", "argument", "${otel.sampling}")
                : Map.of("type", "always_off"));
        env.add(Map.of("name", "PLATFORM_POD_UID", "valueFrom",
                Map.of("fieldRef", Map.of("fieldPath", "metadata.uid"))));
        spec.put("resource", Map.of("resourceAttributes", Map.of(
                "cluster.name", "${cluster.name}", "k8s.pod.uid", "$(PLATFORM_POD_UID)")));
        spec.put("java", logs
                ? Map.of("env", List.of(
                        Map.of("name", "OTEL_INSTRUMENTATION_LOGBACK_APPENDER_ENABLED", "value", "true"),
                        Map.of("name", "OTEL_INSTRUMENTATION_LOG4J_APPENDER_ENABLED", "value", "true")))
                : Map.of());
        spec.put("python", Map.of());

        return Map.of(
                "apiVersion", "opentelemetry.io/v1alpha1",
                "kind", "Instrumentation",
                "metadata", Map.of("name", name, "namespace", NAMESPACE),
                "spec", spec);
    }

    /** 仅授权网关 Collector 查询元数据，应用和 sidecar 不需要集群读权限。 */
    static List<Map<String, Object>> gatewayRbac() {
        String role = GATEWAY + "-metadata";
        String group = "rbac.authorization.k8s.io";
        return List.of(
                Map.of("apiVersion", group + "/v1", "kind", "ClusterRole", "metadata", Map.of("name", role),
                        "rules", List.of(
                                Map.of("apiGroups", List.of(""), "resources", List.of("pods", "namespaces", "nodes"),
                                        "verbs", List.of("get", "list", "watch")),
                                Map.of("apiGroups", List.of("apps"), "resources", List.of("replicasets"),
                                        "verbs", List.of("get", "list", "watch")))),
                Map.of("apiVersion", group + "/v1", "kind", "ClusterRoleBinding", "metadata", Map.of("name", role),
                        "roleRef", Map.of("apiGroup", group, "kind", "ClusterRole", "name", role),
                        "subjects", List.of(Map.of("kind", "ServiceAccount", "name", GATEWAY_SERVICE,
                                "namespace", NAMESPACE))));
    }

    /** 构建遥测网关的部署与采集配置。 */
    private static Map<String, Object> gateway(boolean logsEnabled, int replicas, String tempoTlsMode,
                                               GatewayResources resources, boolean esInsecureSkipVerify) {
        Map<String, Object> exporters = new LinkedHashMap<>();
        // Tempo 的明文和证书设置只影响链路导出。
        exporters.put("otlp/tempo", tempoExporter(tempoTlsMode));
        if (logsEnabled) {
            // ES 只读取日志表单中的证书选项，关闭日志时不创建导出器。
            exporters.put("elasticsearch", elasticsearchExporter(esInsecureSkipVerify));
        }

        Map<String, Object> pipelines = new LinkedHashMap<>();
        pipelines.put("traces", Map.of(
                "receivers", List.of("otlp"),
                "processors", GATEWAY_PROCESSORS,
                "exporters", List.of("otlp/tempo")));
        // 平台指标由 Prometheus 抓取，网关只接收链路和按需启用的日志。
        if (logsEnabled) {
            pipelines.put("logs", Map.of(
                    "receivers", List.of("otlp"),
                    "processors", GATEWAY_PROCESSORS,
                    "exporters", List.of("elasticsearch")));
        }

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("receivers", Map.of("otlp", Map.of("protocols", Map.of(
                "grpc", Map.of("endpoint", "0.0.0.0:4317"),
                "http", Map.of("endpoint", "0.0.0.0:4318")))));
        // 在两个信号共用的处理器中统一清理和回填可信的 Kubernetes 属性。
        config.put("processors", gatewayProcessors());
        config.put("exporters", exporters);
        config.put("service", Map.of("pipelines", pipelines));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("mode", "deployment");
        spec.put("replicas", replicas);
        spec.put("image", CONTRIB_IMAGE);
        spec.put("ports", List.of(
                Map.of("name", "otlp-grpc", "port", 4317, "protocol", "TCP"),
                Map.of("name", "otlp-http", "port", 4318, "protocol", "TCP")));
        // 关闭日志时同时省略 ES 地址和 Secret 引用，避免网关等待未创建的 Secret。
        spec.put("env", gatewayEnv(logsEnabled));
        spec.put("resources", Map.of(
                "requests", Map.of("cpu", resources.cpuRequest(), "memory", resources.memoryRequest()),
                "limits", Map.of("cpu", resources.cpuLimit(), "memory", resources.memoryLimit())));
        spec.put("config", config);

        return Map.of(
                "apiVersion", "opentelemetry.io/v1beta1",
                "kind", "OpenTelemetryCollector",
                "metadata", Map.of("name", GATEWAY, "namespace", NAMESPACE),
                "spec", spec);
    }

    /** Tempo 使用 gRPC，正常校验证书时沿用 Collector 的 TLS 默认值。 */
    private static Map<String, Object> tempoExporter(String mode) {
        Map<String, Object> exporter = new LinkedHashMap<>();
        exporter.put("endpoint", "${env:TEMPO_ENDPOINT}");
        switch (mode == null ? "plaintext" : mode) {
            case "tls" -> {
                // 受信证书无需覆盖默认的 TLS 配置。
            }
            case "tls-skip-verify" -> exporter.put("tls", Map.of("insecure_skip_verify", true));
            default -> exporter.put("tls", Map.of("insecure", true));
        }
        return exporter;
    }

    /** ES 通过网关环境变量读取地址与凭据，证书校验开关按布尔值传给 Collector。 */
    private static Map<String, Object> elasticsearchExporter(boolean skipVerify) {
        return Map.of(
                "endpoints", List.of("${env:ES_ENDPOINT}"),
                "user", "${env:ES_USERNAME}",
                "password", "${env:ES_PASSWORD}",
                "tls", Map.of("insecure_skip_verify", skipVerify),
                // 日志查询按相同的固定前缀和日期定位普通索引。
                "logs_index", LOG_INDEX_PREFIX,
                "logstash_format", Map.of("enabled", true, "prefix_separator", "-", "date_format", "%Y.%m.%d"),
                // 0.161.0 忽略 mapping.mode，限制 allowed_modes 避免默认写入数据流。
                "mapping", Map.of("allowed_modes", List.of("none")));
    }

    /** 链路和日志共用同一套身份匹配与租户归属规则。 */
    private static Map<String, Object> gatewayProcessors() {
        return Map.of(
                "memory_limiter", Map.of(
                        "check_interval", "1s",
                        "limit_percentage", 80,
                        "spike_limit_percentage", 20),
                // 集群由平台写入。0.161.0 不覆盖非空字段，先清掉应用自报的归属和名称，保留匹配所需的 UID。
                "resource", Map.of("attributes", List.of(
                        Map.of("key", "cluster.name", "value", "${cluster.name}", "action", "upsert"),
                        Map.of("key", "k8s.namespace.name", "action", "delete"),
                        Map.of("key", "k8s.pod.ip", "action", "delete"),
                        Map.of("key", "platform.allocation.id", "action", "delete"),
                        Map.of("key", "k8s.pod.name", "action", "delete"),
                        Map.of("key", "k8s.deployment.name", "action", "delete"),
                        Map.of("key", "k8s.statefulset.name", "action", "delete"),
                        Map.of("key", "k8s.daemonset.name", "action", "delete"),
                        Map.of("key", "k8s.job.name", "action", "delete"),
                        Map.of("key", "k8s.node.name", "action", "delete"))),
                "k8sattributes", Map.of(
                        "auth_type", "serviceAccount",
                        "wait_for_metadata", true,
                        "extract", Map.of("metadata", List.of(
                                "k8s.namespace.name", "k8s.pod.name", "k8s.pod.uid",
                                "k8s.deployment.name", "k8s.statefulset.name",
                                "k8s.daemonset.name", "k8s.job.name", "k8s.node.name"),
                                // 只从匹配到的命名空间读取租户分配标识。
                                "labels", List.of(Map.of("from", "namespace", "tag_name", "platform.allocation.id",
                                        "key", NamespaceOwnership.LABEL))),
                        // 同一条规则要求连接来源和 Pod UID 同时匹配，不能回退到业务自报的 IP。
                        "pod_association", List.of(Map.of("sources", List.of(
                                Map.of("from", "connection"),
                                Map.of("from", "resource_attribute", "name", "k8s.pod.uid"))))),
                "batch", Map.of("timeout", "5s", "send_batch_size", 8192));
    }

    private static List<Map<String, Object>> gatewayEnv(boolean logsEnabled) {
        List<Map<String, Object>> env = new ArrayList<>();
        env.add(Map.of("name", "TEMPO_ENDPOINT", "value", "${tempo.endpoint}"));
        if (logsEnabled) {
            // 日志关闭时不引用 platform-otel-es（平台不会创建它），否则 Pod 会因缺 Secret 起不来
            env.add(Map.of("name", "ES_ENDPOINT", "value", "${otel.es.endpoint}"));
            // 用户名/密码都来自平台在集群内生成的 platform-otel-es（来源 Secret 固定 username/password 两个 key）
            env.add(Map.of("name", "ES_USERNAME", "valueFrom", Map.of("secretKeyRef",
                    Map.of("name", "platform-otel-es", "key", "username"))));
            env.add(Map.of("name", "ES_PASSWORD", "valueFrom", Map.of("secretKeyRef",
                    Map.of("name", "platform-otel-es", "key", "password"))));
        }
        return env;
    }
}

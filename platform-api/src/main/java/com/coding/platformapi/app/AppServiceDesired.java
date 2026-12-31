package com.coding.platformapi.app;

import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.app.AppGpuRequest;
import com.coding.common.exception.EnumResponseType;
import com.coding.platformapi.app.AppEnvResolver.AppEnvRow;
import com.coding.platformapi.services.validation.ProjectedVolumeValidator;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 服务期望配置（desired_json）的规范化与读取。纯函数。
 *
 * <p>白名单：未知字段一律拒绝，而不是悄悄丢弃或放行 —— 快照会原样存库，
 * 放行一个叫 password 的字段就等于把口令写进了不可变的发布记录。
 * 环境变量里凭据应是 Secret 名 + 键，或 {@code ${依赖.字段}} 引用；
 * 按名字猜出的「疑似明文凭据」只给 {@link #warnings} 提示，不阻断保存和发布。
 */
public final class AppServiceDesired {

    /** 除 imageRepo/imageTag/port/replicas/env 外，原样透传给 AppWorkloadValues 的参数。 */
    private static final Set<String> PASSTHROUGH = Set.of(
            "command", "args", "imagePullPolicy", "imagePullSecrets",
            "cpuRequest", "memoryRequest", "cpuLimit", "memoryLimit",
            "persistenceEnabled", "storageSize", "storageClass", "mountPath",
            "autoscalingEnabled", "minReplicas", "maxReplicas", "targetCpu", "targetMemory",
            "probeEnabled", "probePath", "metricsEnabled", "metricsPath");

    /** 调度与挂载：结构比普通参数复杂，单独校验后写进 desired */
    private static final Set<String> SCHEDULING = Set.of("nodeSelector", "tolerations", "affinity",
            "volumes", "volumeMounts");

    /** 挂载来源。hostPath 触及节点文件系统，只给平台管理员（AppServiceConfigService / AppCanaryService 把关） */
    public static final String VOLUME_HOST_PATH = "hostPath";
    /** 卷类型与工作负载页一致（types/workload.ts VolumeDef.type） */
    private static final Set<String> VOLUME_TYPES = Set.of("emptyDir", "configMap", "secret",
            "persistentVolumeClaim", VOLUME_HOST_PATH, "projected", "downwardAPI", "csi", "nfs");
    private static final Set<String> HOST_PATH_TYPES = Set.of(
            "Directory", "DirectoryOrCreate", "File", "FileOrCreate", "Socket", "CharDevice", "BlockDevice");
    private static final int VOLUMES_MAX = 20;
    private static final int MOUNTS_MAX = 40;
    private static final int AFFINITY_MAX_CHARS = 64 * 1024;
    private static final Set<String> AFFINITY_KINDS = Set.of("nodeAffinity", "podAffinity", "podAntiAffinity");
    private static final Set<String> TOLERATION_EFFECTS = Set.of("NoSchedule", "PreferNoSchedule", "NoExecute");
    private static final Pattern DNS_LABEL = Pattern.compile("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$");
    private static final Pattern DNS_SUBDOMAIN = Pattern.compile("^[a-z0-9]([-a-z0-9.]*[a-z0-9])?$");
    /** 带可选前缀的 label key：{@code example.com/disktype} 或 {@code disktype} */
    private static final Pattern LABEL_KEY = Pattern.compile(
            "^([a-z0-9]([-a-z0-9]*[a-z0-9])?(\\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*/)?[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?$");

    private static final Set<String> CORE = Set.of("imageRepo", "imageTag", "port", "replicas", "env", "configFiles",
            "expose", "gatewayPathPrefix", "nodePort", "otel", "probeType", "gpuSpecId", "gpuCards", "gpuUpdateStrategy");

    /** 接入 OTel 后由平台写的环境变量：用户同名变量与平台值谁生效不可预期，故接入时拒绝 */
    public static final Set<String> OTEL_RESERVED_ENV = Set.of(
            "OTEL_SERVICE_NAME", "OTEL_TRACES_SAMPLER", "OTEL_TRACES_SAMPLER_ARG");
    private static final Set<String> OTEL_FIELDS = Set.of("language", "logs", "logMode", "logFile");
    private static final Set<String> OTEL_LANGUAGES = Set.of("java", "python");
    private static final List<String> HPA_KEYS = List.of(
            "autoscalingEnabled", "minReplicas", "maxReplicas", "targetCpu", "targetMemory");

    /** 对外暴露方式：目前只有 NodePort（HTTPRoute 等网关方式以后再加）。不暴露 = 不存这个键 */
    public static final String EXPOSE_NODEPORT = "nodeport";
    /** 网关端口池暴露（HTTP → HTTPRoute，TCP → TCPRoute）；端口锁在分配表里，不进期望配置 */
    public static final String EXPOSE_GATEWAY_HTTP = "gateway-http";
    public static final String EXPOSE_GATEWAY_HTTPS = "gateway-https";
    public static final String EXPOSE_GATEWAY_TCP = "gateway-tcp";
    /** K8s 默认 service-node-port-range */
    static final int NODE_PORT_MIN = BusinessResourcePolicy.NODE_PORT_MIN;
    static final int NODE_PORT_MAX = BusinessResourcePolicy.NODE_PORT_MAX;

    /** 配置文件可引用的地址类字段。内置用户名即使不来自 Secret，也只允许通过环境变量提供。 */
    public static final List<String> FILE_REF_FIELDS = AppEnvResolver.FILE_REF_FIELDS;

    /** 一个路径段：不含空白、引号、反斜杠等，避免挂载路径被 shell / YAML 误读。 */
    private static final Pattern PATH_SEGMENT = Pattern.compile("^[A-Za-z0-9._@+=,-]+$");
    private static final int FILES_MAX = 20;
    /** 配置文件总大小上限：ConfigMap 硬上限 1MiB，快照与清单里还要各存一份 */
    private static final int FILES_TOTAL_BYTES_MAX = 512 * 1024;

    private static final Set<String> SENSITIVE_LAST = Set.of("PASSWORD", "PWD", "PASSWD", "SECRET", "TOKEN", "APIKEY");

    private AppServiceDesired() {
    }

    /** 整理服务期望配置并检查字段之间的约束。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalize(Map<String, Object> raw) {
        return normalize(raw, Set.of());
    }

    /** Only previously persisted copy slots may survive draft validation. */
    public static Map<String, Object> normalize(Map<String, Object> raw, Set<String> retainedSlots) {
        return normalize(raw, retainedSlots, null);
    }

    /** 整理服务期望配置并检查字段之间的约束。 */
    public static Map<String, Object> normalize(Map<String, Object> raw, Set<String> retainedSlots, Integer previousNodePort) {
        if (raw == null) {
            throw bad("服务配置为空");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        String repo = text(raw.get("imageRepo"));
        String tag = text(raw.get("imageTag"));
        if (repo.isEmpty() || repo.matches(".*\\s.*")) {
            throw bad("请填写镜像仓库地址（不含 tag）");
        }
        if (tag.isEmpty() || tag.matches(".*\\s.*")) {
            throw bad("请填写镜像 tag");
        }
        out.put("imageRepo", repo);
        out.put("imageTag", tag);
        Integer port = integer(raw.get("port"), "端口");
        if (port != null) {
            if (port < 1 || port > 65535) {
                throw bad("端口必须在 1-65535 之间");
            }
            out.put("port", port);
        }
        Integer replicas = integer(raw.get("replicas"), "副本数");
        if (replicas == null) {
            replicas = 1;
        }
        if (replicas < 0) {
            throw bad("副本数不能为负");
        }
        out.put("replicas", replicas);
        AppGpuRequest gpu = AppGpuRequest.from(raw);
        if (gpu != null) {
            out.put("gpuSpecId", gpu.specId());
            out.put("gpuCards", gpu.cards());
            // 启用持久化时不保留 GPU 的 ReleaseFirst 策略。
            if (gpu.releaseFirst() && !Boolean.TRUE.equals(raw.get("persistenceEnabled"))) {
                out.put("gpuUpdateStrategy", "ReleaseFirst");
            }
        }
        // 先校验并整理环境变量，后续启用观测时还要排查平台保留变量冲突。
        out.put("env", normalizeEnv(raw.get("env")));
        // 根据端口和持久化开关解析数据卷路径，用它检查配置文件挂载冲突。
        List<Map<String, Object>> files = normalizeConfigFiles(raw.get("configFiles"), dataMountPath(raw, port));
        if (!files.isEmpty()) {
            out.put("configFiles", files);   // 空列表不存：否则「没有 vs 空」会被当成待发布改动
        }
        // 结合服务端口校验暴露方式，未变更的 NodePort 可沿用原值。
        normalizeExpose(raw, port, out, previousNodePort);
        // 只显式保存 TCP 探针，缺省或 HTTP 探针沿用默认行为。
        normalizeProbeType(raw.get("probeType"), out);
        // 校验服务级观测配置，用数据卷挂载路径检查文件日志目录是否冲突。
        Map<String, Object> otel = normalizeOtel(raw.get("otel"), dataMountPath(raw, port));
        if (otel != null) {
            for (Map<String, Object> row : (List<Map<String, Object>>) out.get("env")) {
                if (OTEL_RESERVED_ENV.contains(row.get("name"))) {
                    throw bad("已接入可观测，环境变量 " + row.get("name") + " 由平台设置，请删除");
                }
            }
            out.put("otel", otel);
        }
        if (raw.containsKey("mesh")) {
            throw bad("服务网格是应用级设置，请在应用的「应用设置」里配置");
        }
        normalizeScheduling(raw, out, files, otel, retainedSlots);
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            String k = e.getKey();
            if (CORE.contains(k) || SCHEDULING.contains(k) || "buildSource".equals(k)) {
                continue;
            }
            if (!PASSTHROUGH.contains(k)) {
                throw bad("不支持的配置项：" + k);
            }
            if (e.getValue() != null) {
                out.put(k, e.getValue());
            }
        }
        return out;
    }

    /** 探针类型：http（缺省，不存——旧数据没有这个键）/ tcp（tcpSocket 探服务端口，纯 TCP 服务用）。 */
    private static void normalizeProbeType(Object raw, Map<String, Object> out) {
        String t = text(raw).toLowerCase();
        if (t.isEmpty() || "http".equals(t)) {
            return;
        }
        if (!"tcp".equals(t)) {
            throw bad("不支持的探针类型：" + raw + "（可选 HTTP / TCP）");
        }
        out.put("probeType", "tcp");
    }

    /**
     * 对外暴露：{@code expose} 取 none / nodeport / gateway-http / gateway-https / gateway-tcp（大小写不敏感），
     * none 与空都不存（否则「没有 vs none」会成待发布改动）。都只对有端口的服务有意义。
     * {@code nodePort} 只属于 NodePort 方式：填了必须在 30000-32767；可空 = 保存时由平台挑一个空闲的写进来
     * （{@code NodePortAllocator}，不交给 K8s 随机）。
     * 网关方式的端口由平台从应用端口池分配（保存时锁定），这里不收。
     */
    private static void normalizeExpose(Map<String, Object> raw, Integer port, Map<String, Object> out, Integer previousNodePort) {
        String expose = text(raw.get("expose")).toLowerCase();
        boolean https = EXPOSE_GATEWAY_HTTPS.equals(expose);
        if (raw.get("gatewayPathPrefix") != null) {
            if (!https || !(raw.get("gatewayPathPrefix") instanceof String path)) {
                throw bad("只有网关 HTTPS 可以配置路径前缀，且必须为字符串");
            }
            try {
                String prefix = AppGatewayHttps.pathPrefix(path);
                if (prefix != null) {
                    out.put("gatewayPathPrefix", prefix);
                }
            } catch (IllegalArgumentException e) {
                throw bad(e.getMessage());
            }
        }
        Integer nodePort = integer(raw.get("nodePort"), "NodePort 端口");
        if (expose.isEmpty() || "none".equals(expose)) {
            if (nodePort != null) {
                throw bad("只有选择 NodePort 暴露时才能填 NodePort 端口");
            }
            return;
        }
        boolean gateway = https || EXPOSE_GATEWAY_HTTP.equals(expose) || EXPOSE_GATEWAY_TCP.equals(expose);
        if (!EXPOSE_NODEPORT.equals(expose) && !gateway) {
            throw bad("不支持的暴露方式：" + raw.get("expose") + "（可选 NodePort / 网关 HTTP / 网关 HTTPS / 网关 TCP）");
        }
        if (port == null) {
            throw bad("后台进程没有端口，不能对外暴露；请先填写端口");
        }
        if (gateway) {
            if (nodePort != null) {
                throw bad("只有选择 NodePort 暴露时才能填 NodePort 端口（网关方式的端口由平台从端口池分配）");
            }
            out.put("expose", expose);
            return;
        }
        out.put("expose", EXPOSE_NODEPORT);
        if (nodePort != null) {
            if (!nodePort.equals(previousNodePort) && (nodePort < NODE_PORT_MIN || nodePort > NODE_PORT_MAX)) {
                throw bad("NodePort 端口必须在 " + NODE_PORT_MIN + "-" + NODE_PORT_MAX + " 之间，留空由平台分配");
            }
            out.put("nodePort", nodePort);
        }
    }

    /**
     * 服务级可观测：应用语言 + 日志采集。链路追踪是应用级设置（{@link AppSettings}），这里只存语言——
     * 应用开了追踪时，选了语言的服务才注入探针。语言与日志都没有 = 不存（返回 null）。
     * 语义与工作负载页「可观测接入」一致（{@code OtelInjection}）。
     */
    private static Map<String, Object> normalizeOtel(Object raw, String dataMount) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> m)) {
            throw bad("可观测配置格式错误");
        }
        for (Object k : m.keySet()) {
            if ("tracing".equals(k) || "sampling".equals(k)) {
                throw bad("链路追踪是应用级设置，请在应用的「应用设置」里开关");
            }
            if (!OTEL_FIELDS.contains(String.valueOf(k))) {
                throw bad("不支持的可观测配置项：" + k);
            }
        }
        boolean logs = Boolean.TRUE.equals(m.get("logs"));
        String language = text(m.get("language")).toLowerCase();
        if (!language.isEmpty() && !OTEL_LANGUAGES.contains(language)) {
            throw bad("不支持的应用语言：" + m.get("language"));
        }
        if (!logs && language.isEmpty()) {
            return null;
        }
        String logMode = text(m.get("logMode")).isEmpty() ? "app" : text(m.get("logMode")).toLowerCase();
        if (!"app".equals(logMode) && !"file".equals(logMode)) {
            throw bad("不支持的日志采集方式：" + m.get("logMode"));
        }
        boolean fileLogs = logs && "file".equals(logMode);
        if (logs && !fileLogs && language.isEmpty()) {
            throw bad("「日志框架」方式采集日志时请选择应用语言（java / python）");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (!language.isEmpty()) {
            out.put("language", language);
        }
        out.put("logs", logs);
        if (logs) {
            out.put("logMode", logMode);
        }
        if (fileLogs) {
            String file = text(m.get("logFile"));
            int slash = file.lastIndexOf('/');
            if (!file.startsWith("/") || slash <= 0 || slash == file.length() - 1) {
                throw bad("日志文件必须是容器内具体文件的绝对路径（如 /var/log/nginx/access.log）");
            }
            // 日志目录会挂一个 emptyDir：与数据卷同一个挂载点会被 apiserver 拒绝（重复 mountPath），保存时就拦
            if (dataMount != null && file.substring(0, slash).equals(dataMount)) {
                throw bad("日志目录 " + dataMount + " 与持久化数据卷的挂载路径相同，请把日志写到子目录（如 " + dataMount + "/logs/）");
            }
            out.put("logFile", file);
        }
        return out;
    }

    /**
     * HPA 区间校验：只在 HPA 相关键有变化时跑（{@code before} 为 null = 新建），
     * 与 HPA 无关的保存（比如只改镜像）不因存量脏数据被拒。
     */
    public static void validateHpaChange(Map<String, Object> before, Map<String, Object> after) {
        if (after == null || !Boolean.TRUE.equals(after.get("autoscalingEnabled"))) {
            return;
        }
        if (before != null && HPA_KEYS.stream().allMatch(k -> Objects.equals(before.get(k), after.get(k)))) {
            return;
        }
        Integer min = integer(after.get("minReplicas"), "最小副本");
        Integer max = integer(after.get("maxReplicas"), "最大副本");
        int lo = min == null ? 1 : min;
        int hi = max == null ? 10 : max;
        if (lo < 1 || lo > hi) {
            throw bad("自动扩缩容的副本范围不合法：需要 1 ≤ 最小副本 ≤ 最大副本");
        }
        for (String k : List.of("targetCpu", "targetMemory")) {
            Integer t = integer(after.get(k), "目标利用率");
            if (t != null && (t < 1 || t > 100)) {
                throw bad("目标利用率必须在 1-100 之间");
            }
        }
    }

    /** 网关方式的协议：HTTP / HTTPS / TCP；不是网关方式返回 null */
    public static String gatewayProtocol(Map<String, Object> desired) {
        Object expose = desired == null ? null : desired.get("expose");
        if (EXPOSE_GATEWAY_HTTPS.equals(expose)) {
            return "HTTPS";
        }
        if (EXPOSE_GATEWAY_HTTP.equals(expose)) {
            return "HTTP";
        }
        return EXPOSE_GATEWAY_TCP.equals(expose) ? "TCP" : null;
    }

    /**
     * 服务协议（内部灰度设计 §4.4，前端 releaseUtil.serviceProtocol 同口径）：网关 HTTPS 终止 TLS 后为 HTTP；网关 TCP 暴露 → TCP；否则 TCP 探针 → TCP；否则 HTTP。
     */
    public static String serviceProtocol(Map<String, Object> desired) {
        if (desired == null) {
            return "HTTP";
        }
        if (EXPOSE_GATEWAY_HTTPS.equals(desired.get("expose"))) {
            return "HTTP";
        }
        if (EXPOSE_GATEWAY_TCP.equals(desired.get("expose"))) {
            return "TCP";
        }
        return "tcp".equals(desired.get("probeType")) ? "TCP" : "HTTP";
    }

    /** 读取服务指定的节点端口。 */
    public static Integer nodePort(Map<String, Object> desired) {
        return desired != null && EXPOSE_NODEPORT.equals(desired.get("expose"))
                && desired.get("nodePort") instanceof Number n ? n.intValue() : null;
    }

    /** 保存和晋级补入使用同一校验顺序，名称通过后才允许解析内容。 */
    static List<Map<String, Object>> normalizeEnv(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        if (!(raw instanceof List<?> list)) {
            throw bad("环境变量必须是列表");
        }
        Set<String> names = new LinkedHashSet<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                throw bad("环境变量行格式错误");
            }
            // 只整理标识字段，保留模板中的空格和美元符号。
            AppEnvRow row = envRow(entry);
            // 与发布前复核共用变量名和保留前缀规则，保存仍沿用原来的重名提示。
            String issue = AppEnvResolver.nameProblem(row.name());
            if (issue != null) {
                throw bad(issue);
            }
            if (!names.add(row.name())) {
                throw bad("环境变量重复：" + row.name());
            }
            // 只保存原始模板或 Secret 位置，不在草稿中生成运行期隐藏变量。
            out.add(normalizeEnvRow(row));
        }
        return out;
    }

    /** Secret 行只保存引用位置，其他行按原始文本中是否包含依赖引用确定类型。 */
    private static Map<String, Object> normalizeEnvRow(AppEnvRow row) {
        // 拒绝不完整的 Secret 和残缺引用，文本类型继续按实际内容判定。
        String issue = AppEnvResolver.valueProblem(row);
        if (issue != null) {
            throw bad(issue);
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("name", row.name());
        if ("SECRET".equals(row.kind())) {
            normalized.put("kind", "SECRET");
            normalized.put("secretName", row.secretName());
            normalized.put("secretKey", row.secretKey());
            return normalized;
        }
        String value = row.value() == null ? "" : row.value();
        normalized.put("kind", AppEnvResolver.hasReference(value) ? "REF" : "LITERAL");
        normalized.put("value", value);
        return normalized;
    }

    /** 持久化数据卷的挂载点；只有「有端口 + 开持久化」才会建 StatefulSet 数据卷，其余返回 null。 */
    private static String dataMountPath(Map<String, Object> raw, Integer port) {
        if (port == null || !Boolean.TRUE.equals(raw.get("persistenceEnabled"))) {
            return null;
        }
        String p = text(raw.get("mountPath"));
        return p.isEmpty() ? "/data" : p;
    }

    /**
     * 配置文件：每个文件以只读 subPath 挂到容器里。路径必须是绝对路径、指向文件（不以 / 结尾）、
     * 不含 . / .. / 空段；同一服务内不能重复、不能一个是另一个的上级目录，也不能落在持久化数据卷里。
     * 内容可引用 {@code ${x.host|port|address|url}}，渲染时替换；不能引用凭据。
     */
    private static List<Map<String, Object>> normalizeConfigFiles(Object raw, String dataMount) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        if (!(raw instanceof List<?> list)) {
            throw bad("配置文件必须是列表");
        }
        if (list.size() > FILES_MAX) {
            throw bad("配置文件最多 " + FILES_MAX + " 个");
        }
        List<String> paths = new ArrayList<>();
        long total = 0;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw bad("配置文件格式错误");
            }
            String path = text(m.get("path"));
            String content = m.get("content") == null ? "" : String.valueOf(m.get("content"));
            assertFilePath(path);
            // 先校验文件之间的路径，再检查持久化挂载，最后才检查内容和总大小。
            checkFilePaths(path, paths, dataMount);
            assertFileContent(path, content);
            total += content.getBytes(StandardCharsets.UTF_8).length;
            paths.add(path);
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("path", path);
            f.put("content", content);
            out.add(f);
        }
        if (total > FILES_TOTAL_BYTES_MAX) {
            throw bad("配置文件总大小不能超过 " + FILES_TOTAL_BYTES_MAX / 1024 + " KiB");
        }
        return out;
    }

    /** 重复路径单独提示，嵌套冲突按表单中首次出现的路径报告。 */
    private static void checkFilePaths(String path, List<String> paths, String dataMount) {
        if (paths.contains(path)) {
            throw bad("配置文件路径重复：" + path);
        }
        String other = firstOverlappingPath(path, paths);
        if (other != null) {
            throw bad("配置文件 " + path + " 与 " + other + " 互相嵌套：文件不能放在另一个文件的路径下");
        }
        if (dataMount == null) {
            return;
        }
        String mount = dataMount.endsWith("/") && dataMount.length() > 1
                ? dataMount.substring(0, dataMount.length() - 1) : dataMount;
        if (overlaps(path, mount)) {
            throw bad("配置文件 " + path + " 与持久化挂载路径 " + mount + " 冲突");
        }
    }

    /** 检查配置文件的挂载路径是否可用。 */
    private static void assertFilePath(String path) {
        if (path.isEmpty()) {
            throw bad("请填写配置文件路径");
        }
        if (!path.startsWith("/")) {
            throw bad("配置文件路径必须是绝对路径（以 / 开头）：" + path);
        }
        if (path.length() > 255) {
            throw bad("配置文件路径过长：" + path);
        }
        if (path.endsWith("/")) {
            throw bad("配置文件路径要指向文件，不能以 / 结尾：" + path);
        }
        for (String seg : path.substring(1).split("/", -1)) {
            if (seg.equals("..")) {
                throw bad("配置文件路径不能包含 ..：" + path);
            }
            if (seg.isEmpty() || seg.equals(".") || !PATH_SEGMENT.matcher(seg).matches()) {
                throw bad("配置文件路径不合法（只允许字母、数字和 . _ - @ + = ,，不能有空段或 .）：" + path);
            }
        }
    }

    private static void assertFileContent(String path, String content) {
        // 配置文件会写入 ConfigMap，保存和发布都只允许引用地址字段。
        String problem = AppEnvResolver.fileContentProblem(path, content);
        if (problem != null) {
            throw bad(problem);
        }
    }

    /**
     * 提示（WARN，不阻断发布）：名字以 PASSWORD / PWD / PASSWD / SECRET / TOKEN / API_KEY 结尾、
     * 且值里除合法 {@code ${x.y}} 引用外还有字面文本的变量。按 {@code _} 分词看末尾词，
     * 所以 TOKEN_TTL、MAX_TOKENS、PASSWORD_MIN_LENGTH 不会误报。
     */
    public static List<String> warnings(Map<String, Object> desired) {
        List<String> out = new ArrayList<>();
        for (AppEnvRow row : envRows(desired)) {
            if ("SECRET".equals(row.kind()) || !looksSensitive(row.name())) {
                continue;
            }
            if (!AppEnvResolver.stripReferences(row.value()).isEmpty()) {
                out.add("环境变量 " + row.name() + " 看起来是凭据却写了明文，建议改用依赖引用（${依赖.password}）或已有 Secret");
            }
        }
        return out;
    }

    static boolean looksSensitive(String name) {
        String[] t = name.toUpperCase().split("[_.-]");
        if (t.length == 0) {
            return false;   // 只由分隔符组成的名字，split 得到空数组
        }
        String last = t[t.length - 1];
        if (SENSITIVE_LAST.contains(last)) {
            return true;
        }
        return t.length >= 2 && "KEY".equals(last) && "API".equals(t[t.length - 2]);
    }

    /** 有端口 → SERVICE，没有 → WORKER。原样传给 k8s-server。 */
    public static String kindOf(Map<String, Object> desired) {
        return desired != null && desired.get("port") instanceof Number ? "SERVICE" : "WORKER";
    }

    /** 提取服务镜像配置。 */
    public static String image(Map<String, Object> desired) {
        return text(desired.get("imageRepo")) + ":" + text(desired.get("imageTag"));
    }

    /** 提取服务端口配置。 */
    public static Integer port(Map<String, Object> desired) {
        return desired.get("port") instanceof Number n ? n.intValue() : null;
    }

    /** 保存和快照读取都保留变量值的首尾空格，只整理标识字段。 */
    private static AppEnvRow envRow(Map<?, ?> row) {
        String value = row.get("value") == null ? null : String.valueOf(row.get("value"));
        return new AppEnvRow(text(row.get("name")), text(row.get("kind")).toUpperCase(Locale.ROOT),
                value, text(row.get("secretName")), text(row.get("secretKey")));
    }

    /** 提取可识别的环境变量行供引用分析使用，发布入口会核对列表和行是否完整。 */
    public static List<AppEnvRow> envRows(Map<String, Object> desired) {
        List<AppEnvRow> rows = new ArrayList<>();
        if (desired == null || !(desired.get("env") instanceof List<?> list)) {
            return rows;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> entry) {
                rows.add(envRow(entry));
            }
        }
        return rows;
    }

    /** 配置文件 [{path, content}]（原文，引用未替换）；没有则为空列表。 */
    public static List<Map<String, String>> configFiles(Map<String, Object> desired) {
        List<Map<String, String>> out = new ArrayList<>();
        if (desired == null || !(desired.get("configFiles") instanceof List<?> list)) {
            return out;
        }
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                out.add(Map.of("path", text(m.get("path")),
                        "content", m.get("content") == null ? "" : String.valueOf(m.get("content"))));
            }
        }
        return out;
    }

    /** 被引用的依赖/服务 key：环境变量 + 配置文件内容（供使用方反查、移除守卫、拓扑与就绪检查）。 */
    public static Set<String> references(Map<String, Object> desired) {
        // 从环境变量提取引用键，保留首次出现的顺序。
        Set<String> out = new LinkedHashSet<>(AppEnvResolver.references(envRows(desired)));
        // 合并配置文件内容中的引用，避免只在文件中使用的依赖被误判为未使用。
        configFiles(desired).forEach(f -> out.addAll(AppEnvResolver.referencesIn(f.get("content"))));
        return out;
    }

    /**
     * 调度与挂载：nodeSelector / tolerations / affinity / volumes + volumeMounts。
     *
     * <p>空值不写进 desired —— 否则「没有这个键」和「空对象」会被当成待发布改动。
     * 形状与工作负载页一致（types/workload.ts）：affinity 是紧凑结构（required / preferred），
     * 卷是 {@code VolumeDef}（按 type 存对应的子对象），挂载点单独放 {@code volumeMounts}。
     * 换成 K8s 原生形状在发布渲染时做（{@link AppScheduling}），desired 里保留用户填的样子。
     */
    private static void normalizeScheduling(Map<String, Object> raw, Map<String, Object> out,
                                            List<Map<String, Object>> files, Map<String, Object> otel, Set<String> retainedSlots) {
        Map<String, String> nodeSelector = normalizeNodeSelector(raw.get("nodeSelector"));
        if (nodeSelector != null) {
            out.put("nodeSelector", nodeSelector);
        }
        List<Map<String, Object>> tolerations = normalizeTolerations(raw.get("tolerations"));
        if (!tolerations.isEmpty()) {
            out.put("tolerations", tolerations);
        }
        Map<String, Object> affinity = normalizeAffinity(raw.get("affinity"));
        if (affinity != null) {
            out.put("affinity", affinity);
        }
        // 校验卷声明时保留复制流程允许暂留的槽位，后续用卷名核对挂载关系。
        List<Map<String, Object>> volumes = normalizeVolumes(raw.get("volumes"), retainedSlots);
        if (!volumes.isEmpty()) {
            out.put("volumes", volumes);
        }
        Set<String> names = new LinkedHashSet<>();
        volumes.forEach(v -> names.add(text(v.get("name"))));
        // 用已声明的卷名校验挂载引用，同时避开数据卷、配置文件和日志目录。
        List<Map<String, Object>> mounts = normalizeVolumeMounts(raw.get("volumeMounts"), names,
                dataMountPath(raw, integer(raw.get("port"), "端口")), files, logDir(otel));
        if (!mounts.isEmpty()) {
            out.put("volumeMounts", mounts);
        }
    }

    /** 检查是否含受限卷，复制时由应用卷校验复核当前操作人的管理员资格。 */
    public static boolean usesRestrictedVolume(Map<String, Object> desired) {
        if (desired == null || !(desired.get("volumes") instanceof List<?> list)) {
            return false;
        }
        return list.stream().anyMatch(v -> v instanceof Map<?, ?> m
                && BusinessResourcePolicy.RESTRICTED_VOLUMES.contains(String.valueOf(m.get("type"))));
    }

    private static Map<String, String> normalizeNodeSelector(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> m)) {
            throw bad("节点选择必须是键值对");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = text(e.getKey());
            if (!LABEL_KEY.matcher(k).matches()) {
                throw bad("节点选择标签名不合法：" + k);
            }
            out.put(k, text(e.getValue()));
        }
        return out.isEmpty() ? null : out;
    }

    /** 规范化节点污点容忍配置。 */
    private static List<Map<String, Object>> normalizeTolerations(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw bad("容忍必须是列表");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw bad("容忍行格式错误");
            }
            String operator = text(m.get("operator"));
            if (operator.isEmpty()) {
                operator = "Equal";
            }
            if (!"Equal".equals(operator) && !"Exists".equals(operator)) {
                throw bad("容忍的 operator 只能是 Equal / Exists");
            }
            String key = text(m.get("key"));
            String value = text(m.get("value"));
            String effect = text(m.get("effect"));
            if (key.isEmpty() && !"Exists".equals(operator)) {
                throw bad("容忍必须填 key（operator=Exists 且不填 key 表示容忍所有污点）");
            }
            if (!key.isEmpty() && !LABEL_KEY.matcher(key).matches()) {
                throw bad("容忍的 key 不合法：" + key);
            }
            if ("Exists".equals(operator) && !value.isEmpty()) {
                throw bad("operator=Exists 时不能填 value");
            }
            if (!effect.isEmpty() && !TOLERATION_EFFECTS.contains(effect)) {
                throw bad("容忍的 effect 只能是 " + String.join(" / ", TOLERATION_EFFECTS));
            }
            Integer seconds = integer(m.get("tolerationSeconds"), "容忍时间");
            if (seconds != null && (seconds < 0 || !"NoExecute".equals(effect))) {
                throw bad("容忍时间只能是非负整数、且只用于 effect=NoExecute");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key);
            row.put("operator", operator);
            if (!value.isEmpty()) {
                row.put("value", value);
            }
            if (!effect.isEmpty()) {
                row.put("effect", effect);
            }
            if (seconds != null) {
                row.put("tolerationSeconds", seconds);
            }
            out.add(row);
        }
        return out;
    }

    /** 整理亲和性配置并校验约束。 */
    private static Map<String, Object> normalizeAffinity(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> m)) {
            throw bad("亲和性必须是对象");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (!AFFINITY_KINDS.contains(k)) {
                throw bad("亲和性只允许 " + String.join(" / ", AFFINITY_KINDS) + "：" + k);
            }
            if (!(e.getValue() instanceof Map)) {
                throw bad("亲和性 " + k + " 必须是对象");
            }
            out.put(k, e.getValue());
        }
        if (out.isEmpty()) {
            return null;
        }
        if (String.valueOf(out).length() > AFFINITY_MAX_CHARS) {
            throw bad("亲和性配置过大（超过 64 KiB）");
        }
        return out;
    }

    /** 卷定义：{@code VolumeDef}（type 决定子对象），只校验与规整，不碰挂载点 */
    private static List<Map<String, Object>> normalizeVolumes(Object raw, Set<String> retainedSlots) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw bad("卷定义必须是列表");
        }
        if (list.size() > VOLUMES_MAX) {
            throw bad("卷最多 " + VOLUMES_MAX + " 个");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw bad("卷定义格式错误");
            }
            String name = text(m.get("name"));
            if (!DNS_LABEL.matcher(name).matches() || name.length() > 63) {
                throw bad("卷名必须是 DNS 标签（小写字母、数字、连字符，至多 63 位）：" + name);
            }
            if (!names.add(name)) {
                throw bad("卷名重复：" + name);
            }
            String type = text(m.get("type"));
            if (!VOLUME_TYPES.contains(type)) {
                throw bad("不支持的卷类型：" + type + "（可选 " + String.join(" / ", VOLUME_TYPES) + "）");
            }
            Map<String, Object> sub = m.get(type) instanceof Map<?, ?> sm
                    ? new LinkedHashMap<>((Map<String, Object>) sm) : null;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("type", type);
            if ("projected".equals(type)) {
                // 在规整权限数值前校验原始来源，避免小数或溢出整数被 intValue() 截断。
                ProjectedVolumeValidator.validate(name, sub);
            }
            // 沿用各类卷的存储格式，投影来源仍按用户提交的顺序保存。
            row.put(type, normalizeVolumeSource(name, type, sub, retainedSlots));
            out.add(row);
        }
        return out;
    }

    /** 按类型校验并规整卷来源（与工作负载页的 VolumeDef 同形，空键不存） */
    private static Map<String, Object> normalizeVolumeSource(String name, String type, Map<String, Object> sub, Set<String> retainedSlots) {
        switch (type) {
            case "emptyDir" -> {
                Map<String, Object> out = new LinkedHashMap<>();
                String medium = text(sub == null ? null : sub.get("medium"));
                if (!medium.isEmpty() && !"Memory".equals(medium)) {
                    throw bad("卷 " + name + " 的介质只能是空或 Memory");
                }
                if (!medium.isEmpty()) {
                    out.put("medium", medium);
                }
                Object size = sub == null ? null : sub.get("sizeLimit");
                if (size != null) {
                    if (!(size instanceof Number n) || n.doubleValue() < 0) {
                        throw bad("卷 " + name + " 的大小上限必须是非负数（字节）");
                    }
                    out.put("sizeLimit", ((Number) size).longValue());
                }
                return out;
            }
            case "configMap", "secret" -> {
                String field = "configMap".equals(type) ? "name" : "secretName";
                String source = text(sub == null ? null : sub.get(field));
                if (!isValidVolumeReference(source, retainedSlots)) {
                    throw bad("卷 " + name + " 引用的 " + field + " 不合法：" + source);
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put(field, source);
                List<Map<String, Object>> items = normalizeItems(sub.get("items"), name);
                if (!items.isEmpty()) {
                    out.put("items", items);
                }
                return out;
            }
            case "persistentVolumeClaim" -> {
                String claim = text(sub == null ? null : sub.get("claimName"));
                if (!isValidVolumeReference(claim, retainedSlots)) {
                    throw bad("卷 " + name + " 引用的 PVC 名称不合法：" + claim);
                }
                return Map.of("claimName", claim);
            }
            case VOLUME_HOST_PATH -> {
                String path = text(sub == null ? null : sub.get("path"));
                assertHostPath(path);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("path", path);
                String pathType = sub == null ? "" : text(sub.get("type"));
                if (!pathType.isEmpty() && !HOST_PATH_TYPES.contains(pathType)) {
                    throw bad("hostPath 类型不支持：" + pathType);
                }
                if (!pathType.isEmpty()) {
                    out.put("type", pathType);
                }
                return out;
            }
            case "projected" -> {
                return normalizeVolumeEntries(sub, "sources", "卷 " + name + " 的 projected 至少需要一个投影来源");
            }
            case "downwardAPI" -> {
                return normalizeVolumeEntries(sub, "items", "卷 " + name + " 的 downwardAPI 至少需要一个文件项");
            }
            case "csi" -> {
                String driver = text(sub == null ? null : sub.get("driver"));
                if (driver.isEmpty()) {
                    throw bad("卷 " + name + " 的 CSI 驱动名不能为空");
                }
                Map<String, Object> out = new LinkedHashMap<>(sub);
                if (out.get("nodePublishSecretRef") instanceof Map<?, ?> ref) {
                    String secretName = text(ref.get("name"));
                    if (secretName.isEmpty()) {
                        out.remove("nodePublishSecretRef");
                    } else {
                        out.put("nodePublishSecretRef", Map.of("name", secretName));
                    }
                }
                return out;
            }
            case "nfs" -> {
                String server = text(sub == null ? null : sub.get("server"));
                String path = text(sub == null ? null : sub.get("path"));
                if (server.isEmpty() || path.isEmpty()) {
                    throw bad("卷 " + name + " 的 NFS 服务器与共享路径都不能为空");
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("server", server);
                out.put("path", path);
                if (Boolean.TRUE.equals(sub.get("readOnly"))) {
                    out.put("readOnly", true);
                }
                return out;
            }
            default -> throw bad("不支持的卷类型：" + type);
        }
    }

    /** 编辑复制后的应用时，已保存的资源占位符可以保留，其他引用仍须符合资源命名规则。 */
    private static boolean isValidVolumeReference(String reference, Set<String> retainedSlots) {
        return retainedSlots.contains(reference)
                || (DNS_SUBDOMAIN.matcher(reference).matches() && reference.length() <= 253);
    }

    /** 投影卷已校验原始权限和条目。与独立 Downward API 卷共用列表非空检查和存储格式。 */
    private static Map<String, Object> normalizeVolumeEntries(Map<String, Object> sub, String field, String emptyMessage) {
        if (sub == null || !(sub.get(field) instanceof List<?> entries) || entries.isEmpty()) {
            throw bad(emptyMessage);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (sub.get("defaultMode") instanceof Number mode) {
            out.put("defaultMode", mode.intValue());
        }
        out.put(field, entries);
        return out;
    }

    private static List<Map<String, Object>> normalizeItems(Object raw, String name) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw bad("卷 " + name + " 的 items 必须是列表");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw bad("卷 " + name + " 的 items 行格式错误");
            }
            String key = text(m.get("key"));
            String path = text(m.get("path"));
            if (key.isEmpty() || path.isEmpty()) {
                throw bad("卷 " + name + " 的 items 需要同时填 key 与 path");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key);
            row.put("path", path);
            if (m.get("mode") instanceof Number mode) {
                row.put("mode", mode.intValue());
            }
            out.add(row);
        }
        return out;
    }

    /** 挂载点：名字必须引用本次定义的卷；路径不能互相覆盖，也不能遮住持久化卷 / 配置文件 / 日志目录 */
    private static List<Map<String, Object>> normalizeVolumeMounts(Object raw, Set<String> volumeNames,
                                                                   String dataMount,
                                                                   List<Map<String, Object>> files, String logDir) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw bad("挂载点必须是列表");
        }
        if (list.size() > MOUNTS_MAX) {
            throw bad("挂载点最多 " + MOUNTS_MAX + " 个");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> paths = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                throw bad("挂载点格式错误");
            }
            String name = text(m.get("name"));
            if (!volumeNames.contains(name)) {
                throw bad("挂载点引用了不存在的卷：" + name);
            }
            String mountPath = text(m.get("mountPath"));
            assertMountPath(mountPath);
            String other = firstOverlappingPath(mountPath, paths);
            if (other != null) {
                throw bad("挂载路径 " + mountPath + " 与 " + other + " 互相覆盖");
            }
            // 自定义挂载不能覆盖持久化数据目录。
            assertMountClear(mountPath, "持久化数据卷", dataMount);
            for (Map<String, Object> f : files) {
                // 逐个核对配置文件的容器路径，避免卷挂载遮蔽已有文件。
                assertMountClear(mountPath, "配置文件", text(f.get("path")));
            }
            // 同时排除与文件日志采集目录重叠的路径。
            assertMountClear(mountPath, "日志目录", logDir);
            paths.add(mountPath);

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("mountPath", mountPath);
            row.put("readOnly", Boolean.TRUE.equals(m.get("readOnly")));
            String subPath = text(m.get("subPath"));
            if (!subPath.isEmpty()) {
                assertSubPath(subPath);
                row.put("subPath", subPath);
            }
            out.add(row);
        }
        return out;
    }

    /** 配置文件和挂载点共用路径重叠规则，返回先前声明的第一个冲突路径。 */
    private static String firstOverlappingPath(String path, List<String> paths) {
        for (String other : paths) {
            if (overlaps(path, other)) {
                return other;
            }
        }
        return null;
    }

    private static void assertMountPath(String path) {
        if (!path.startsWith("/") || path.length() > 255) {
            throw bad("挂载路径必须是绝对路径：" + path);
        }
        for (String seg : path.substring(1).split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || !PATH_SEGMENT.matcher(seg).matches()) {
                throw bad("挂载路径不合法（只允许字母、数字和 . _ - @ + = ,，不能有空段 / . / ..）：" + path);
            }
        }
    }

    private static void assertHostPath(String path) {
        if (!path.startsWith("/") || path.length() > 255) {
            throw bad("hostPath 必须是节点上的绝对路径：" + path);
        }
        for (String seg : path.substring(1).split("/", -1)) {
            if (seg.equals("..") || seg.equals(".")) {
                throw bad("hostPath 不能包含 . 或 ..：" + path);
            }
        }
    }

    private static void assertSubPath(String subPath) {
        if (subPath.startsWith("/") || subPath.length() > 255) {
            throw bad("subPath 必须是相对于卷根的路径：" + subPath);
        }
        for (String seg : subPath.split("/", -1)) {
            if (seg.isEmpty() || seg.equals("..") || seg.equals(".") || !PATH_SEGMENT.matcher(seg).matches()) {
                throw bad("subPath 不合法：" + subPath);
            }
        }
    }

    /** 挂载路径与某个「已存在的挂载点」重叠（相同 / 一个在另一个下面）都算冲突：会互相遮住 */
    private static void assertMountClear(String mountPath, String what, String other) {
        if (other != null && !other.isEmpty() && overlaps(mountPath, other)) {
            throw bad("挂载路径 " + mountPath + " 与" + what + " " + other + " 冲突");
        }
    }

    /** 按路径段判断相同或父子关系。例如 /data 与 /data/log 冲突，与 /data2 不冲突。 */
    private static boolean overlaps(String a, String b) {
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    /** 文件日志目录（otel.logFile 的父目录）：挂载不能把它遮住 */
    private static String logDir(Map<String, Object> otel) {
        if (otel == null || otel.get("logFile") == null) {
            return null;
        }
        String file = String.valueOf(otel.get("logFile"));
        int slash = file.lastIndexOf('/');
        return slash > 0 ? file.substring(0, slash) : null;
    }

    private static Integer integer(Object o, String label) {
        if (o == null || (o instanceof String s && s.isBlank())) {
            return null;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            throw bad(label + "必须是数字");
        }
    }

    private static String text(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static CloudPlatformException bad(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}

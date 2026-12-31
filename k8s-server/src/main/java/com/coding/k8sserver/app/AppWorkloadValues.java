package com.coding.k8sserver.app;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.app.AppGpuRequest;
import com.coding.common.models.app.AppInjectDTO;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row;
import com.coding.common.models.app.AppNodeDTO;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把节点参数翻译成 chart values。
 *
 * <p>环境变量分两种：普通值 → ConfigMap；引用已有 Secret → {@code valueFrom.secretKeyRef}。
 * **平台不接受明文敏感值**：明文一旦进 spec 就会跟着进 revision 快照与渲染清单，与「密码不落台账」的
 * 硬约束冲突；要敏感就先在「Secret」页建好再引用。
 *
 * <p>WORKER 节点强制关掉持久化与暴露：它没有 Service，也没有卷挂载点，留着只会生成无效字段。
 */
public final class AppWorkloadValues {

    private AppWorkloadValues() {
    }

    /**
     * 组装工作负载模板渲染所需的参数。
     *
     * @param appId 应用标识
     * @param slug 应用短名，写入模板的应用配置
     * @param revision 本次渲染使用的应用发布版本号
     * @param node 提供工作负载参数的服务节点
     */
    public static Map<String, Object> build(String appId, String slug, int revision, AppNodeDTO node) {
        return build(appId, slug, revision, node, List.of());
    }

    /**
     * 组装工作负载模板渲染所需的参数。
     *
     * @param appId 应用标识
     * @param slug 应用短名，写入模板的应用配置
     * @param revision 本次渲染使用的应用发布版本号
     * @param node 提供工作负载参数的服务节点
     * @param inject 合入工作负载环境变量的注入项，包括普通值和 Secret 引用
     */
    public static Map<String, Object> build(String appId, String slug, int revision, AppNodeDTO node,
                                            List<AppInjectDTO> inject) {
        return build(appId, slug, revision, node, inject, null);
    }

    /**
     * 组装工作负载模板渲染所需的参数。
     *
     * @param appId 应用标识
     */
    static Map<String, Object> build(String appId, String slug, int revision, AppNodeDTO node,
                                     List<AppInjectDTO> inject, Row approved) {
        Map<String, Object> params = node.getParams() == null ? Map.of() : node.getParams();
        String image = str(params.get("image"));
        if (image.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请填写镜像：" + node.getKey());
        }
        boolean worker = "WORKER".equalsIgnoreCase(node.getKind());
        // 先拒绝缺少 Secret 名称的引用，避免在分组时误当作普通变量。
        assertSecretRefs(params, node.getKey());
        String mode = worker ? "worker" : "service";

        Map<String, Object> workload = new LinkedHashMap<>();
        workload.put("key", node.getKey());
        workload.put("mode", mode);
        workload.put("image", image);
        workload.put("imagePullPolicy", strOrDefault(params.get("imagePullPolicy"), "IfNotPresent"));
        workload.put("port", num(params.get("port"), 8080));
        workload.put("replicas", num(params.get("replicas"), 1));
        workload.put("command", strings(params.get("command")));
        workload.put("args", strings(params.get("args")));
        // 在用户填写的明文变量之后追加依赖提供的普通值。
        List<Map<String, Object>> env = mergedEnv(params, inject);
        // 将用户和依赖的凭据统一为 Secret 名称和键，模板无需接收口令原文。
        List<Map<String, Object>> secretEnv = mergedSecretEnv(params, inject);
        // 单独保留引用其他变量的拼接值，容器中要等被引用的变量定义后才能展开。
        List<Map<String, Object>> inlineEnv = inlineEnv(inject);
        workload.put("env", env);
        workload.put("secretEnv", secretEnv);
        workload.put("inlineEnv", inlineEnv);
        workload.put("imagePullSecrets", strings(params.get("imagePullSecrets")));
        List<Map<String, Object>> files = configFiles(params);
        workload.put("configFiles", files);
        // 只覆盖「会进容器的配置」，不含 revision：revision 每次发布都变，会让没改配置的发布也滚动。
        // 配置文件以 subPath 挂载，ConfigMap 改了容器里也不会更新，必须靠这个哈希滚动 Pod
        workload.put("configHash", configHash(env, secretEnv, inlineEnv, files));
        // 从节点参数中识别 GPU 请求，后续按请求的规格核对已生效额度。
        AppGpuRequest gpu = AppGpuRequest.from(params);
        // GPU 规格匹配时，按额度对应的资源键把卡数写入主容器 limits。
        workload.put("resources", resources(params, gpu, approved));
        // 仅后台进程或未启用持久化的服务可以按请求先释放 GPU 再更新。
        if (gpu != null && gpu.releaseFirst() && (worker || !bool(params.get("persistenceEnabled")))) {
            workload.put("gpuReleaseFirst", true);
        }
        // 后台进程即使带有持久化参数，也不会启用此处的持久卷配置。
        workload.put("persistence", persistence(params, worker));
        // 没有指定内存目标时用 0，模板据此省略该伸缩指标。
        workload.put("autoscaling", autoscaling(params));
        // 默认开：HTTP 服务需要探针；非 HTTP 服务由用户在节点里关掉
        workload.put("probe", Map.of(
                "enabled", !Boolean.FALSE.equals(params.get("probeEnabled")),
                "type", "tcp".equals(params.get("probeType")) ? "tcp" : "http",
                "path", strOrDefault(params.get("probePath"), "/")));
        workload.put("metrics", Map.of(
                "enabled", bool(params.get("metricsEnabled")),
                "path", strOrDefault(params.get("metricsPath"), "/metrics")));
        // 通用注入参数（platform-api 由 desired.otel / desired.mesh 翻译而来，这里只透传，不做业务判断）。
        // 这些字段直接体现在 Pod 模板或 Service 中，单独修改 Service 标签不应改变 Pod 的配置摘要。
        workload.put("podAnnotations", stringMap(params.get("podAnnotations")));
        workload.put("podLabels", stringMap(params.get("podLabels")));
        workload.put("serviceLabels", stringMap(params.get("serviceLabels")));
        workload.put("extraEnv", nameValues(params.get("extraEnv")));
        // 节点选择和容忍项在这里整理，亲和性与卷使用 API 传入的 Kubernetes 结构。
        workload.put("nodeSelector", stringMap(params.get("nodeSelector")));
        // 补齐默认操作符，空键只保留 Exists 类型的容忍项。
        workload.put("tolerations", tolerations(params));
        workload.put("affinity", params.get("podAffinity") instanceof Map<?, ?> a ? a : Map.of());
        if (gpu != null) {
            // 已有调度条件组装完成后，再叠加获批 GPU 规格的节点限制。
            AppGpuPlacement.constrain(workload, approved);
        }
        workload.put("extraVolumes", maps(params.get("podVolumes")));
        workload.put("extraVolumeMounts", maps(params.get("podVolumeMounts")));
        String logMountDir = str(params.get("logMountDir"));
        workload.put("logVolume", Map.of("enabled", !logMountDir.isBlank(), "mountDir", logMountDir));
        // 后台进程不暴露服务，即使参数中保留了原来的暴露方式也按 none 处理。
        String exposeType = worker ? "none" : strOrDefault(params.get("expose"), "none").toLowerCase();
        workload.put("expose", Map.of(
                "type", exposeType,
                "port", num(params.get("port"), 8080),
                // 非 NodePort 模式固定传 0，NodePort 模式缺少分配端口时还会被业务清单校验拒绝。
                "nodePort", "nodeport".equals(exposeType) ? num(params.get("nodePort"), 0) : 0,
                // Service 端口名：Istio 按端口名判协议，TCP 服务若叫 http 会被 waypoint 当 HTTP 解析（内部灰度设计 §4.4）
                "portName", "tcp".equals(str(params.get("protocol")).toLowerCase()) ? "tcp" : "http"));

        // 外部路由需同时指定监听集合和监听器名称，后台进程不生成路由。
        workload.put("route", route(params, worker));
        // 内部网格路由还要求灰度配置有效，父资源为本服务的 Service。
        workload.put("meshRoute", meshRoute(params, worker));

        Map<String, Object> app = new LinkedHashMap<>();
        app.put("id", appId);
        app.put("slug", slug);
        app.put("revision", revision);
        return Map.of("app", app, "workload", workload);
    }

    /**
     * 网关端口池暴露：{@code params.route = {kind: http|tcp, parentName, sectionName, pathPrefix?}}（platform-api 分配端口后生成）。
     * 路由挂到命名空间 ListenerSet 的某个 listener 上，后端是本服务的 ClusterIP Service；
     * 后台进程没有 Service，不生成。
     */
    private static Map<String, Object> route(Map<String, Object> params, boolean worker) {
        if (worker || !(params.get("route") instanceof Map<?, ?> r)) {
            return Map.of("enabled", false);
        }
        String kind = str(r.get("kind")).toLowerCase();
        String parentName = str(r.get("parentName"));
        String sectionName = str(r.get("sectionName"));
        if (!("http".equals(kind) || "tcp".equals(kind)) || parentName.isBlank() || sectionName.isBlank()) {
            return Map.of("enabled", false);
        }
        // 以服务端口构建后端，灰度参数按 HTTP 与 TCP 各自的条件转换。
        LinkedHashMap<String, Object> route = new LinkedHashMap<String, Object>(Map.of("enabled", true, "kind", kind, "parentName", parentName,
                "sectionName", sectionName, "port", num(params.get("port"), 8080),
                "canary", canary(r.get("canary"), "tcp".equals(kind))));
        // 域名由 Istio 组件管理的 HTTPS 监听限制，切换域名时无需重新发布应用。
        if (r.get("pathPrefix") != null) {
            if (!"http".equals(kind) || !(r.get("pathPrefix") instanceof String raw)) {
                throw new BusinessValidationException("路径前缀仅适用于 HTTPRoute，且必须为字符串");
            }
            String prefix = AppGatewayHttps.pathPrefix(raw);
            if (prefix != null) {
                route.put("pathPrefix", prefix);
            }
        }
        return route;
    }

    /**
     * 网格路由（内部灰度）：{@code params.meshRoute = {kind: http|tcp, canary: {service, weight, header}}}（platform-api 生成）。
     * 挂在本服务的 Service 上（GAMMA），经 waypoint 的集群内调用按权重分到两个后端；何时生成由 platform-api 决定。
     */
    private static Map<String, Object> meshRoute(Map<String, Object> params, boolean worker) {
        if (worker || !(params.get("meshRoute") instanceof Map<?, ?> r)) {
            return Map.of("enabled", false);
        }
        String kind = str(r.get("kind")).toLowerCase();
        Map<String, Object> canary = canary(r.get("canary"), "tcp".equals(kind));
        if (!("http".equals(kind) || "tcp".equals(kind)) || !Boolean.TRUE.equals(canary.get("enabled"))) {
            return Map.of("enabled", false);
        }
        return Map.of("enabled", true, "kind", kind, "port", num(params.get("port"), 8080), "canary", canary);
    }

    /**
     * 入口灰度后端：{@code route.canary = {service, weight, header: {name, value} | null}}（platform-api 生成）。
     * 权重截到 0-100；TCP 没有 header 匹配，忽略 header。
     */
    private static Map<String, Object> canary(Object raw, boolean tcp) {
        if (!(raw instanceof Map<?, ?> c) || str(c.get("service")).isBlank()) {
            return Map.of("enabled", false);
        }
        int weight = Math.max(0, Math.min(100, num(c.get("weight"), 0)));
        String headerName = "";
        String headerValue = "";
        if (!tcp && c.get("header") instanceof Map<?, ?> h) {
            headerName = str(h.get("name"));
            headerValue = str(h.get("value"));
        }
        return Map.of("enabled", true, "service", str(c.get("service")), "weight", weight,
                "headerName", headerName, "headerValue", headerValue);
    }

    /** 用户手填的普通变量 + 依赖注入的普通值。 */
    static List<Map<String, Object>> mergedEnv(Map<String, Object> params, List<AppInjectDTO> inject) {
        List<Map<String, Object>> out = new ArrayList<>(plainEnv(params));
        for (AppInjectDTO d : inject == null ? List.<AppInjectDTO>of() : inject) {
            if (!d.isInline() && (d.getSecretName() == null || d.getSecretName().isBlank())) {
                out.add(Map.of("name", d.getName(), "value", d.getValue() == null ? "" : d.getValue()));
            }
        }
        return out;
    }

    /** 含 {@code $(_REF_n)} 的拼接值：直接写进容器 env，且必须排在 secretEnv 之后（K8s 只展开先定义的变量）。 */
    static List<Map<String, Object>> inlineEnv(List<AppInjectDTO> inject) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AppInjectDTO d : inject == null ? List.<AppInjectDTO>of() : inject) {
            if (d.isInline()) {
                out.add(Map.of("name", d.getName(), "value", d.getValue() == null ? "" : d.getValue()));
            }
        }
        return out;
    }

    /**
     * 配置文件 → {@code [{key, path, content}]}，key 作 {@code <name>-files} ConfigMap 的键与 subPath。
     * 路径与内容由 platform-api 校验并替换好引用，这里只编号。
     */
    static List<Map<String, Object>> configFiles(Map<String, Object> params) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(params.get("configFiles") instanceof List<?> list)) {
            return out;
        }
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                out.add(Map.of("key", "file-" + out.size(), "path", str(m.get("path")),
                        "content", str(m.get("content"))));
            }
        }
        return out;
    }

    private static String configHash(List<Map<String, Object>> env, List<Map<String, Object>> secretEnv,
                                     List<Map<String, Object>> inlineEnv, List<Map<String, Object>> files) {
        StringBuilder sb = new StringBuilder();
        // 三类变量分组并按固定顺序参与摘要，区分明文、Secret 引用和拼接值。
        append(sb, "env", env);
        append(sb, "secretEnv", secretEnv);
        append(sb, "inlineEnv", inlineEnv);
        if (!files.isEmpty()) {
            append(sb, "files", files);   // 没有配置文件时哈希与之前一致，不让既有服务因升级而滚动
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 32);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void append(StringBuilder sb, String tag, List<Map<String, Object>> list) {
        sb.append(tag).append('[');
        for (Map<String, Object> m : list) {
            // 长度前缀，避免「a|bc」与「ab|c」拼出同一串
            m.keySet().stream().sorted().forEach(k -> {
                String v = String.valueOf(m.get(k));
                sb.append(k).append('=').append(v.length()).append(':').append(v).append(';');
            });
            sb.append('|');
        }
        sb.append(']');
    }

    /** 用户引用的 Secret + 依赖注入的凭据引用；都不带口令本体。 */
    static List<Map<String, Object>> mergedSecretEnv(Map<String, Object> params, List<AppInjectDTO> inject) {
        List<Map<String, Object>> out = new ArrayList<>(secretRefs(params));
        for (AppInjectDTO d : inject == null ? List.<AppInjectDTO>of() : inject) {
            if (d.getSecretName() != null && !d.getSecretName().isBlank()) {
                out.add(Map.of("name", d.getName(), "secretName", d.getSecretName(),
                        "secretKey", d.getSecretKey() == null ? d.getName() : d.getSecretKey()));
            }
        }
        return out;
    }

    /** 提取明文环境变量配置。 */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> plainEnv(Map<String, Object> params) {
        return envList(params).stream()
                .filter(e -> !bool(e.get("secret")))
                .map(e -> Map.<String, Object>of("name", str(e.get("name")), "value", str(e.get("value"))))
                .toList();
    }

    /** 引用已有 Secret 的条目：只有名字与键，没有值。 */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> secretRefs(Map<String, Object> params) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : envList(params)) {
            if (!bool(e.get("secret"))) {
                continue;
            }
            // 用户未指定 Secret 键时，按环境变量名读取对应条目。
            out.add(Map.of(
                    "name", str(e.get("name")),
                    "secretName", str(e.get("secretName")),
                    "secretKey", strOrDefault(e.get("secretKey"), str(e.get("name")))));
        }
        return out;
    }

    /** 勾了「引用 Secret」却没填 Secret 名 → 直接报错，别静默变成一个空值的普通变量。 */
    private static void assertSecretRefs(Map<String, Object> params, String nodeKey) {
        for (Map<String, Object> e : envList(params)) {
            if (bool(e.get("secret")) && str(e.get("secretName")).isBlank()) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "环境变量 " + str(e.get("name")) + " 引用了 Secret 但没填 Secret 名（节点 " + nodeKey + "）");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> envList(Map<String, Object> params) {
        Object raw = params.get("env");
        return raw instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    private static Map<String, String> stringMap(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            m.forEach((k, v) -> {
                if (k != null && v != null) {
                    out.put(String.valueOf(k), String.valueOf(v));
                }
            });
        }
        return out;
    }

    private static List<Map<String, Object>> nameValues(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object o : list) {
            if (o instanceof Map<?, ?> m && m.get("name") != null) {
                out.add(Map.of("name", String.valueOf(m.get("name")),
                        "value", m.get("value") == null ? "" : String.valueOf(m.get("value"))));
            }
        }
        return out;
    }

    /** 容忍：[{key, operator, value, effect, tolerationSeconds}] → chart 直接 toYaml（空 key 只允许 Exists） */
    static List<Map<String, Object>> tolerations(Map<String, Object> params) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(params.get("tolerations") instanceof List<?> list)) {
            return out;
        }
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String operator = strOrDefault(m.get("operator"), "Equal");
            String key = str(m.get("key"));
            if (key.isBlank() && !"Exists".equals(operator)) {
                continue;   // platform-api 已拦；渲染器不造非法容忍
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key);
            row.put("operator", operator);
            if (!str(m.get("value")).isBlank()) {
                row.put("value", str(m.get("value")));
            }
            if (!str(m.get("effect")).isBlank()) {
                row.put("effect", str(m.get("effect")));
            }
            if (m.get("tolerationSeconds") instanceof Number n) {
                row.put("tolerationSeconds", n.intValue());
            }
            out.add(row);
        }
        return out;
    }

    /** 已经是 K8s 原生的对象列表（卷定义 / 挂载点）：原样交给模板 toYaml */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> maps(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    private static Map<String, Object> resources(Map<String, Object> params, AppGpuRequest gpu, Row approved) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("requests", Map.of(
                "cpu", strOrDefault(params.get("cpuRequest"), "100m"),
                "memory", strOrDefault(params.get("memoryRequest"), "128Mi")));
        LinkedHashMap<String, String> limits = new LinkedHashMap<String, String>();
        limits.put("cpu", strOrDefault(params.get("cpuLimit"), "1"));
        limits.put("memory", strOrDefault(params.get("memoryLimit"), "1Gi"));
        if (gpu != null) {
            if (approved == null || !gpu.specId().equals(approved.specId())) {
                throw new BusinessValidationException("主容器 GPU 规格尚无已生效额度：" + gpu.specId());
            }
            limits.put(approved.resourceKey(), Integer.toString(gpu.cards()));
        }
        r.put("limits", limits);
        return r;
    }

    private static Map<String, Object> persistence(Map<String, Object> params, boolean worker) {
        return Map.of(
                "enabled", !worker && bool(params.get("persistenceEnabled")),
                "size", strOrDefault(params.get("storageSize"), "1Gi"),
                "storageClass", strOrDefault(params.get("storageClass"), ""),
                "mountPath", strOrDefault(params.get("mountPath"), "/data"));
    }

    private static Map<String, Object> autoscaling(Map<String, Object> params) {
        return Map.of(
                "enabled", bool(params.get("autoscalingEnabled")),
                "minReplicas", num(params.get("minReplicas"), 1),
                "maxReplicas", num(params.get("maxReplicas"), 10),
                "targetCpu", num(params.get("targetCpu"), 60),
                // 0 = 不加内存指标（存量快照没有这个键，渲染结果不变）
                "targetMemory", num(params.get("targetMemory"), 0));
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(String::valueOf).toList();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static String strOrDefault(Object o, String def) {
        String s = str(o);
        return s.isBlank() ? def : s;
    }

    private static int num(Object o, int def) {
        return o instanceof Number n ? n.intValue() : def;
    }

    private static boolean bool(Object o) {
        return Boolean.TRUE.equals(o);
    }
}

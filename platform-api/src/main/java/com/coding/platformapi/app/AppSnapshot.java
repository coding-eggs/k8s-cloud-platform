package com.coding.platformapi.app;

import java.util.Set;
import java.util.TreeSet;
import com.coding.data.models.system.PlatformAppDependency;
import java.util.LinkedHashSet;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 发布快照：服务期望配置（引用保持未解析）+ 依赖清单 + 应用级设置（{@link AppSettings}，空 = 未设置，JSON 里不出现）。
 *
 * <p>不含任何口令值：服务侧由 {@link AppServiceDesired} 白名单保证，
 * 外部依赖只留连接地址和 Secret 名/键（{@link #scrubExternal} 白名单之外的字段一律丢掉）。
 *
 * @param services 按服务键保存的期望配置，引用尚未解析
 * @param dependencies 应用依赖清单
 * @param app 应用级设置
 * @param retained 保留且不参与本次发布的服务键
 */
public record AppSnapshot(Map<String, Map<String, Object>> services, List<PlatformAppDependency> dependencies,
                          Map<String, Object> app, Set<String> retained) {

    /**
     * 构建包含应用级设置的发布快照，所有服务都参与本次发布。
     *
     * @param services 按服务键保存的期望配置
     * @param dependencies 发布所需的依赖清单
     * @param app 应用级设置，传入 {@code null} 视为未设置
     */
    public AppSnapshot(Map<String, Map<String, Object>> services, List<PlatformAppDependency> dependencies,
                       Map<String, Object> app) {
        this(services, dependencies, app, Set.of());
    }

    /** 保留完整快照用于回滚和计算删除差集，只有本次要写入的服务参与渲染和发布校验。 */
    public Map<String, Map<String, Object>> publishing() {
        if (retained.isEmpty()) {
            return services;
        }
        LinkedHashMap<String, Map<String, Object>> publishing = new LinkedHashMap<>(services);
        publishing.keySet().removeAll(retained);
        return publishing;
    }

    /** 选择性发布和跨环境晋级都只保留未选且所引用服务地址不变的线上服务。 */
    public Set<String> retainedFor(List<String> selected, Map<String, Map<String, Object>> next) {
        Set<String> keep = new LinkedHashSet<>(next.keySet());
        keep.removeAll(selected);
        // 用下一版线上配置检查引用，不能让未发布的草稿改变是否复用清单的判断。
        keep.removeIf(key -> referencesChangedEndpoint(next.get(key), next));
        return Set.copyOf(keep);
    }

    /** 环境变量和配置文件都可能引用服务地址。依赖键和新增服务不参与端口比较。 */
    private boolean referencesChangedEndpoint(Map<String, Object> desired, Map<String, Map<String, Object>> next) {
        for (String ref : AppServiceDesired.references(desired)) {
            if (!services.containsKey(ref)) {
                continue;
            }
            if (!next.containsKey(ref)) {
                return true;
            }
            Integer previousPort = AppServiceDesired.port(services.get(ref));
            if (!Objects.equals(previousPort, AppServiceDesired.port(next.get(ref)))) {
                return true;
            }
        }
        return false;
    }

    /** 筛选需要保留的快照节点。 */
    public Set<String> retainedNodes() {
        // 保留服务对应的灰度节点也要加入集合，节点名由原服务键派生。
        LinkedHashSet<String> nodes = new LinkedHashSet<>(retained);
        for (String key : retained) {
            if (AppCanary.of(services.get(key)) != null) {
                nodes.add(AppCanary.nodeKey(key));
            }
        }
        return nodes;
    }

    public static final ObjectMapper JSON = JsonMapper.builder().build();

    /**
     * 缺少应用级设置时使用空映射，已有配置原样保留。保留服务仍在完整快照中，发布时按服务键排除。
     *
     * @param services 按服务键保存的期望配置
     * @param dependencies 发布所需的依赖清单
     * @param app 应用级设置，传入 {@code null} 视为未设置
     * @param retained 保留现有配置、本次无需发布的服务键
     */
    public AppSnapshot {
        app = app == null ? new LinkedHashMap<>() : app;
    }

    /**
     * 仅用服务和依赖创建快照，不附加应用级设置，也不排除任何服务。
     *
     * @param services 按服务键保存的期望配置
     * @param dependencies 发布所需的依赖清单
     */
    public AppSnapshot(Map<String, Map<String, Object>> services, List<PlatformAppDependency> dependencies) {
        this(services, dependencies, null);
    }

    /** 构造不含已有配置的初始快照。 */
    public static AppSnapshot empty() {
        return new AppSnapshot(new TreeMap<>(), List.of());
    }

    /** 该服务在本快照里的生效配置（合并了应用级设置）；快照里没有该服务返回 null */
    public Map<String, Object> effective(String key) {
        return AppSettings.effective(services.get(key), app);
    }

    /** 将快照内容还原为应用快照。 */
    @SuppressWarnings("unchecked")
    public static AppSnapshot parse(String json) {
        if (json == null || json.isBlank()) {
            return empty();
        }
        JsonNode root = JSON.readTree(json);
        Map<String, Map<String, Object>> services = new TreeMap<>();
        JsonNode s = root.get("services");
        if (s != null && s.isObject()) {
            for (Map.Entry<String, JsonNode> e : s.properties()) {
                services.put(e.getKey(), JSON.convertValue(e.getValue(), Map.class));
            }
        }
        List<PlatformAppDependency> deps = new ArrayList<>();
        JsonNode d = root.get("dependencies");
        if (d != null && d.isArray()) {
            for (JsonNode n : d) {
                PlatformAppDependency dep = new PlatformAppDependency();
                dep.setDepKey(n.path("key").asString(""));
                dep.setType(n.path("type").asString(""));
                dep.setOwnership(n.hasNonNull("ownership") ? n.get("ownership").asString() : null);
                dep.setInstanceId(n.hasNonNull("instanceId") ? n.get("instanceId").asString() : null);
                if (n.hasNonNull("external")) {
                    dep.setExternalJson(JSON.writeValueAsString(n.get("external")));
                }
                deps.add(dep);
            }
        }
        Map<String, Object> app = null;
        JsonNode a = root.get("app");
        if (a != null && a.isObject()) {
            app = JSON.convertValue(a, Map.class);
        }
        LinkedHashSet<String> retained = new LinkedHashSet<String>();
        if (root.path("retained").isArray()) {
            for (JsonNode key : root.path("retained")) {
                if (services.containsKey(key.asString())) {
                    retained.add(key.asString());
                }
            }
        }
        return new AppSnapshot(services, deps, app, Set.copyOf(retained));
    }

    /** 将应用快照序列化为 JSON。 */
    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("services", new TreeMap<>(services));
        if (!retained.isEmpty()) {
            root.put("retained", new TreeSet<>(retained));
        }
        List<Map<String, Object>> deps = new ArrayList<>();
        for (PlatformAppDependency dep : dependencies) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", dep.getDepKey());
            m.put("type", dep.getType());
            m.put("ownership", dep.getOwnership());
            m.put("instanceId", dep.getInstanceId());
            Map<String, Object> external = scrubExternal(dep.getExternalJson());
            if (external != null) {
                m.put("external", external);
            }
            deps.add(m);
        }
        root.put("dependencies", deps);
        if (!app.isEmpty()) {
            root.put("app", app);   // 没设置不写：存量快照与引入本功能前逐字相同
        }
        return JSON.writeValueAsString(root);
    }

    /** 只留白名单字段：库里的 external_json 即使被写进了别的东西，也进不了快照。 */
    public static Map<String, Object> scrubExternal(String externalJson) {
        if (externalJson == null || externalJson.isBlank()) {
            return null;
        }
        JsonNode n = JSON.readTree(externalJson);
        Map<String, Object> out = new LinkedHashMap<>();
        for (String f : List.of("protocol", "host", "port", "secretName", "usernameKey", "passwordKey")) {
            JsonNode v = n.get(f);
            if (v != null && !v.isNull()) {
                out.put(f, v.isNumber() ? (Object) v.intValue() : v.asString());
            }
        }
        return out;
    }

    /** 将快照字段解析为键值映射。 */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseMap(String json) {
        return json == null || json.isBlank() ? new LinkedHashMap<>() : JSON.readValue(json, Map.class);
    }
}

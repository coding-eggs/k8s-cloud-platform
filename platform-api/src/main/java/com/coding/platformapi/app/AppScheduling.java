package com.coding.platformapi.app;

import com.coding.platformapi.services.validation.ProjectedVolumeValidator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * desired 里的调度与挂载（形状与工作负载页一致：紧凑 affinity、{@code VolumeDef}、挂载点列表）
 * → K8s 原生字段。chart 直接 {@code toYaml}，k8s-server 不再解释平台语义。
 *
 * <p>省略未填写的分支，保留投影卷中具有匹配语义的空选择器。
 */
public final class AppScheduling {

    private AppScheduling() {
    }

    /** 紧凑 affinity → K8s affinity；没有有效内容返回 null */
    public static Map<String, Object> k8sAffinity(Map<String, Object> compact) {
        if (compact == null || compact.isEmpty()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        // 节点规则分别转换必选条件和带权重的偏好，忽略没有匹配条件的项。
        nodeTerms(compact.get("nodeAffinity"), out);
        // 两种 Pod 规则共用相同的转换方式，分别写回亲和与反亲和字段。
        podTerms(compact.get("podAffinity"), out, "podAffinity");
        podTerms(compact.get("podAntiAffinity"), out, "podAntiAffinity");
        return out.isEmpty() ? null : out;
    }

    /** 节点必选条件按原顺序保留有效项，偏好中未提供数字权重时沿用默认值 1。 */
    private static void nodeTerms(Object raw, Map<String, Object> out) {
        if (!(raw instanceof Map<?, ?> affinity)) {
            return;
        }
        Map<String, Object> node = new LinkedHashMap<>();
        List<?> selectors = affinity.get("required") instanceof Map<?, ?> required
                ? asList(required.get("nodeSelectorTerms")) : List.of();
        List<Map<String, Object>> requiredTerms = new ArrayList<>();
        for (Object selector : selectors) {
            if (!(selector instanceof Map<?, ?> term)) {
                continue;
            }
            // 空条件会改变多个必选条件之间的匹配结果。
            Map<String, Object> converted = nodeTerm(term);
            if (!converted.isEmpty()) {
                requiredTerms.add(converted);
            }
        }
        if (!requiredTerms.isEmpty()) {
            node.put("requiredDuringSchedulingIgnoredDuringExecution", Map.of("nodeSelectorTerms", requiredTerms));
        }

        List<Map<String, Object>> preferredTerms = new ArrayList<>();
        for (Object item : asList(affinity.get("preferred"))) {
            if (!(item instanceof Map<?, ?> entry) || !(entry.get("preference") instanceof Map<?, ?> preference)) {
                continue;
            }
            Map<String, Object> converted = nodeTerm(preference);
            if (converted.isEmpty()) {
                continue;
            }
            Map<String, Object> term = new LinkedHashMap<>();
            term.put("weight", entry.get("weight") instanceof Number w ? w.intValue() : 1);
            term.put("preference", converted);
            preferredTerms.add(term);
        }
        if (!preferredTerms.isEmpty()) {
            node.put("preferredDuringSchedulingIgnoredDuringExecution", preferredTerms);
        }
        if (!node.isEmpty()) {
            out.put("nodeAffinity", node);
        }
    }

    /** 整理 Pod 亲和性匹配条件。 */
    private static void podTerms(Object raw, Map<String, Object> out, String key) {
        if (!(raw instanceof Map<?, ?> m)) {
            return;
        }
        Map<String, Object> k8s = new LinkedHashMap<>();
        List<Map<String, Object>> required = new ArrayList<>();
        for (Object value : asList(m.get("required"))) {
            // 缺少 topologyKey 的条件不能参与调度。
            Map<String, Object> term = value instanceof Map<?, ?> item ? podTerm(item) : null;
            if (term != null) {
                required.add(term);
            }
        }
        if (!required.isEmpty()) {
            k8s.put("requiredDuringSchedulingIgnoredDuringExecution", required);
        }

        List<Map<String, Object>> preferred = new ArrayList<>();
        for (Object value : asList(m.get("preferred"))) {
            if (!(value instanceof Map<?, ?> item) || !(item.get("podAffinityTerm") instanceof Map<?, ?> rawTerm)) {
                continue;
            }
            Map<String, Object> term = podTerm(rawTerm);
            if (term == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("weight", item.get("weight") instanceof Number weight ? weight.intValue() : 1);
            row.put("podAffinityTerm", term);
            preferred.add(row);
        }
        if (!preferred.isEmpty()) {
            k8s.put("preferredDuringSchedulingIgnoredDuringExecution", preferred);
        }
        if (!k8s.isEmpty()) {
            out.put(key, k8s);
        }
    }

    /** 节点亲和的一个 term：只有 matchExpressions / matchFields 有内容才保留（空 term 会废掉整条 required） */
    private static Map<String, Object> nodeTerm(Map<?, ?> term) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> expressions = expressions(term.get("matchExpressions"));
        if (!expressions.isEmpty()) {
            out.put("matchExpressions", expressions);
        }
        List<Map<String, Object>> fields = expressions(term.get("matchFields"));
        if (!fields.isEmpty()) {
            out.put("matchFields", fields);
        }
        return out;
    }

    /** 转换选择器中的匹配表达式。 */
    private static List<Map<String, Object>> expressions(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : asList(raw)) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String key = str(m.get("key"));
            String operator = str(m.get("operator"));
            if (key.isEmpty()) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", key);
            // 未填写操作符时按 In 处理。Exists 和 DoesNotExist 只判断键是否存在，不输出 values。
            row.put("operator", operator.isEmpty() ? "In" : operator);
            if (!"Exists".equals(operator) && !"DoesNotExist".equals(operator)) {
                row.put("values", strings(m.get("values")));
            }
            out.add(row);
        }
        return out;
    }

    /** Pod 亲和 term：K8s 的匹配写在 labelSelector 里；没有 topologyKey 的 term 无意义，丢掉 */
    private static Map<String, Object> podTerm(Map<?, ?> m) {
        String topologyKey = str(m.get("topologyKey"));
        if (topologyKey.isEmpty()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (m.get("matchLabels") instanceof Map<?, ?> labels && !labels.isEmpty()) {
            out.put("labelSelector", Map.of("matchLabels", stringMap(labels)));
        }
        out.put("topologyKey", topologyKey);
        List<String> namespaces = strings(m.get("namespaces"));
        if (!namespaces.isEmpty()) {
            out.put("namespaces", namespaces);
        }
        return out;
    }

    /** 卷定义 → chart 的 volumes 项（K8s 原生卷结构） */
    public static List<Map<String, Object>> k8sVolumes(List<Map<String, Object>> volumes) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (volumes == null) {
            return out;
        }
        for (Map<String, Object> v : volumes) {
            String name = str(v.get("name"));
            String type = str(v.get("type"));
            Map<?, ?> src = v.get(type) instanceof Map<?, ?> config ? config : null;
            if ("projected".equals(type)) {
                // 已保存的快照可直接发布，必须在清理空行前检查来源和同卷路径。
                ProjectedVolumeValidator.validate(name, src);
            }
            if (name.isEmpty() || src == null) {
                continue;
            }
            // 移除平台的 type 字段，按原顺序交给 chart，未知卷沿用原有的跳过处理。
            Map<String, Object> row = volumeRow(name, type, src);
            if (row != null) {
                out.add(row);
            }
        }
        return out;
    }

    /** 组装一条原生卷定义，未知类型没有可写入的来源。 */
    private static Map<String, Object> volumeRow(String name, String type, Map<?, ?> src) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("name", name);
        switch (type) {
            case "emptyDir" -> {
                Map<String, Object> empty = new LinkedHashMap<>();
                String medium = str(src.get("medium"));
                if (!medium.isEmpty()) {
                    empty.put("medium", medium);
                }
                if (src.get("sizeLimit") instanceof Number n && n.longValue() > 0) {
                    // 大小上限从字节转换为清单使用的 Quantity。
                    empty.put("sizeLimit", quantity(n.longValue()));
                }
                source.put("emptyDir", empty);
            }
            case "configMap" -> {
                Map<String, Object> cm = new LinkedHashMap<>();
                cm.put("name", str(src.get("name")));
                // 未指定键时由 Kubernetes 投影全部键。
                copy("items", src, cm);
                source.put("configMap", cm);
            }
            case "secret" -> {
                Map<String, Object> secret = new LinkedHashMap<>();
                secret.put("secretName", str(src.get("secretName")));
                // 只传递文件映射，不展开 Secret 内容。
                copy("items", src, secret);
                source.put("secret", secret);
            }
            case "persistentVolumeClaim" ->
                    source.put("persistentVolumeClaim", Map.of("claimName", str(src.get("claimName"))));
            case "hostPath" -> {
                Map<String, Object> host = new LinkedHashMap<>();
                host.put("path", str(src.get("path")));
                String pathType = str(src.get("type"));
                if (!pathType.isEmpty()) {
                    host.put("type", pathType);
                }
                source.put("hostPath", host);
            }
            // 这三类结构直接交给 Helm，清理空字段时保留信任根选择器的匹配语义。
            case "projected", "downwardAPI", "csi" -> source.put(type, cleaned(src, type));
            case "nfs" -> {
                Map<String, Object> nfs = new LinkedHashMap<>();
                nfs.put("server", str(src.get("server")));
                nfs.put("path", str(src.get("path")));
                if (Boolean.TRUE.equals(src.get("readOnly"))) {
                    nfs.put("readOnly", true);
                }
                source.put("nfs", nfs);
            }
            default -> {
                return null;
            }
        }
        return source;
    }

    /** 挂载点直接就是 K8s 的 volumeMounts 形状 */
    public static List<Map<String, Object>> k8sVolumeMounts(List<Map<String, Object>> mounts) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (mounts == null) {
            return out;
        }
        for (Map<String, Object> m : mounts) {
            String name = str(m.get("name"));
            String mountPath = str(m.get("mountPath"));
            if (name.isEmpty() || mountPath.isEmpty()) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("mountPath", mountPath);
            if (Boolean.TRUE.equals(m.get("readOnly"))) {
                row.put("readOnly", true);
            }
            String subPath = str(m.get("subPath"));
            if (!subPath.isEmpty()) {
                row.put("subPath", subPath);
            }
            out.add(row);
        }
        return out;
    }

    /** 字节 → K8s quantity（整 Gi / Mi 用后缀，否则按字节写） */
    static String quantity(long bytes) {
        if (bytes % (1L << 30) == 0) {
            return (bytes >> 30) + "Gi";
        }
        if (bytes % (1L << 20) == 0) {
            return (bytes >> 20) + "Mi";
        }
        if (bytes % (1L << 10) == 0) {
            return (bytes >> 10) + "Ki";
        }
        return String.valueOf(bytes);
    }

    /** 清理透传对象中的 null 与空集合，保留有实际含义的投影来源和信任根选择器。 */
    private static Map<String, Object> cleaned(Map<?, ?> raw, String parent) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean trustBundle = "clusterTrustBundle".equals(parent);
        raw.forEach((key, rawValue) -> {
            String field = String.valueOf(key);
            // 切换选择方式后，表单清空的另一项按未设置处理，避免同时向集群提交两个字段。
            if (trustBundle && ("name".equals(field) || "signerName".equals(field))
                    && rawValue instanceof String text && text.isBlank()) {
                return;
            }
            // 删除空列表后也要保留显式的信任根选择器和不含文件的 Downward API 来源。
            boolean keepEmpty = trustBundle && "labelSelector".equals(field)
                    || "sources".equals(parent) && "downwardAPI".equals(field);
            Object value = clean(rawValue, field);
            if (value != null) {
                out.put(field, value);
            } else if (keepEmpty && rawValue instanceof Map<?, ?>) {
                out.put(field, Map.of());
            }
        });
        return out;
    }

    private static Object clean(Object raw, String field) {
        if (raw instanceof Map<?, ?> map) {
            // 传入父字段名，避免把普通空对象也当作信任根选择器。
            Map<String, Object> out = cleaned(map, field);
            return out.isEmpty() ? null : out;
        }
        if (!(raw instanceof List<?> list)) {
            return raw;
        }
        List<Object> out = new ArrayList<>();
        for (Object item : list) {
            // 保留列表中有效元素的相对顺序，空列表沿用原来的省略规则。
            Object value = clean(item, field);
            if (value != null) {
                out.add(value);
            }
        }
        return out.isEmpty() ? null : out;
    }

    private static void copy(String key, Map<?, ?> from, Map<String, Object> to) {
        if (from.get(key) instanceof List<?> list && !list.isEmpty()) {
            to.put(key, list);
        }
    }

    private static List<?> asList(Object raw) {
        return raw instanceof List<?> list ? list : List.of();
    }

    private static List<String> strings(Object raw) {
        List<String> out = new ArrayList<>();
        for (Object o : asList(raw)) {
            if (o != null) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }

    private static Map<String, String> stringMap(Map<?, ?> m) {
        Map<String, String> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}

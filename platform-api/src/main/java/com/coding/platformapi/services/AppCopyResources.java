package com.coding.platformapi.services;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Structural references in the supported desired schema. Setters only write to this draft's JSON tree. */
final class AppCopyResources {
    /**
     * 资源引用所在字段及其替换方式。
     *
     * @param path 引用字段路径
     * @param kind 资源类型
     * @param value 原始引用值
     * @param replace 写入新引用值的操作
     */
    record Field(String path, String kind, String value, Consumer<String> replace) {}

    private AppCopyResources() {}

    /** 列出复制应用时需要检查的资源字段。 */
    static List<Field> fields(Map<String, Object> desired) {
        List<Field> result = new ArrayList<>();
        field(result, desired, "storageClass", "storageClass", "STORAGE_CLASS");
        // 保留原列表中的实际位置，便于复制后逐项替换同名凭据。
        imagePullSecretFields(result, desired.get("imagePullSecrets"));
        for (Map<String, Object> env : rows(desired.get("env"))) {
            if ("SECRET".equals(env.get("kind"))) {
                field(result, env, "secretName", "env[" + env.get("name") + "].secretName", "SECRET");
            }
        }
        for (Map<String, Object> volume : rows(desired.get("volumes"))) {
            String type = String.valueOf(volume.get("type"));
            Map<String, Object> source = map(volume.get(type));
            String path = "volumes[" + volume.get("name") + "]." + type;
            switch (type) {
                case "configMap" -> field(result, source, "name", path + ".name", "CONFIG_MAP");
                case "secret" -> field(result, source, "secretName", path + ".secretName", "SECRET");
                case "persistentVolumeClaim" -> field(result, source, "claimName", path + ".claimName", "PVC");
                case "csi" -> field(result, map(source.get("nodePublishSecretRef")), "name",
                        path + ".nodePublishSecretRef.name", "SECRET");
                // 投射卷按来源原序号区分引用，跳过无效来源时也不改变后续路径。
                case "projected" -> projectedFields(result, rows(source.get("sources")), path);
                default -> { }
            }
        }
        return result;
    }

    /** 引用替换直接写回当前草稿中的镜像拉取凭据列表。 */
    private static void imagePullSecretFields(List<Field> result, Object raw) {
        if (!(raw instanceof List<?> list)) {
            return;
        }
        @SuppressWarnings("unchecked")
        List<Object> names = (List<Object>) list;
        for (int i = 0; i < names.size(); i++) {
            if (names.get(i) instanceof String value && !value.isBlank()) {
                int index = i;
                result.add(new Field("imagePullSecrets[" + i + "]", "IMAGE_PULL_SECRET", value,
                        name -> names.set(index, name)));
            }
        }
    }

    /** 每个投射来源按原顺序分别收集三种需要重新绑定的引用。 */
    private static void projectedFields(List<Field> result, List<Map<String, Object>> sources, String path) {
        for (int i = 0; i < sources.size(); i++) {
            Map<String, Object> source = sources.get(i);
            String prefix = path + ".sources[" + i + "].";
            field(result, map(source.get("secret")), "name", prefix + "secret.name", "SECRET");
            field(result, map(source.get("configMap")), "name", prefix + "configMap.name", "CONFIG_MAP");
            field(result, map(source.get("clusterTrustBundle")), "name", prefix + "clusterTrustBundle.name",
                    "CLUSTER_TRUST_BUNDLE");
        }
    }

    private static void field(List<Field> result, Map<String, Object> parent, String key, String path, String kind) {
        if (parent.get(key) instanceof String value && !value.isBlank()) {
            result.add(new Field(path, kind, value, name -> parent.put(key, name)));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    static List<Map<String, Object>> rows(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(AppCopyResources::map).toList();
    }
}

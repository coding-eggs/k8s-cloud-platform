package com.coding.k8score.operations.core;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.utils.Serialization;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 仅修改展示副本。注解可能携带完整的 last-applied 清单，不能直接返回。 */
final class CrdYaml {
    private static final Pattern SENSITIVE = Pattern.compile(
            "(?i)password|passwd|secret|token|credential|private[-_]?key|api[-_]?key|access[-_]?key|"
            + "kubeconfig|authorization|client[-_]?key|caBundle|connectionString|^data$|^stringData$|"
            + "^url$|^uri$|^path$|^tls[.]key$|^args$|^command$|^script$|^env$|^headers$|^value$");
    private static final String MASK = "******";

    private CrdYaml() {}

    static String render(HasMetadata resource) {
        Map<?, ?> copy = Serialization.jsonMapper().convertValue(resource, Map.class);
        redact(copy);
        return Serialization.asYaml(copy);
    }

    @SuppressWarnings("unchecked")
    private static Object redact(Object value) {
        if (value instanceof Map<?, ?> entries) {
            Map<String, Object> map = (Map<String, Object>) entries;
            map.remove("annotations");
            map.remove("managedFields");
            map.replaceAll((key, child) -> SENSITIVE.matcher(key).find() ? MASK : redact(child));
        } else if (value instanceof List<?> items) {
            return items.stream().map(CrdYaml::redact).toList();
        } else if (value instanceof String text && (text.contains("-----BEGIN ")
                || text.contains("://") || text.startsWith("Bearer "))) {
            return MASK;
        }
        return value;
    }
}

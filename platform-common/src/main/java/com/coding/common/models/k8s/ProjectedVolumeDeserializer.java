package com.coding.common.models.k8s;

import com.coding.common.models.k8s.dto.ProjectedVolumeDTO;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Set;

/** 只检查投影卷绑定时会丢失的信息，包括权限的原始类型和未识别的信任根选择条件。 */
public final class ProjectedVolumeDeserializer extends ValueDeserializer<ProjectedVolumeDTO> {

    // 中间树必须保留资源除数的十进制精度和小数位数，不能经过 double。
    private static final ObjectReader TREE = JsonMapper.shared().readerFor(JsonNode.class)
            // 这里只读一个嵌套字段。后续兄弟字段和整个请求的结尾由外层绑定器校验。
            .without(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .with(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES);

    /** 数值范围和来源组合留给写入校验，其他字段继续使用当前请求的 DTO 映射规则。 */
    @Override
    public ProjectedVolumeDTO deserialize(JsonParser parser, DeserializationContext context) {
        JsonNode volume = TREE.readValue(parser);
        // 尚未绑定到 Integer，此时才能区分原始数字和可被 Jackson 强制转换的值。
        requireInteger(volume, "defaultMode", context);
        for (JsonNode source : volume.path("sources")) {
            // 忽略拼错的字段可能把带条件的选择器变成 {}，意外匹配签名者的全部信任根。
            JsonNode selector = source.path("clusterTrustBundle").path("labelSelector");
            if (!Set.of("matchLabels", "matchExpressions").containsAll(selector.propertyNames())) {
                context.reportInputMismatch(ProjectedVolumeDTO.class, "信任根 labelSelector 存在不支持的字段");
            }
            // 只检查三种带文件项的来源，不能按名称递归扫描用户注解里的 mode。
            for (String kind : List.of("configMap", "secret", "downwardAPI")) {
                checkFileModes(source.path(kind).path("items"), context);
            }
        }
        // 反序列化器只标在 VolumeDTO.projected 字段上，读取目标类型时沿用默认绑定。
        return context.readTreeAsValue(volume, ProjectedVolumeDTO.class);
    }

    private static void checkFileModes(JsonNode items, DeserializationContext context) {
        for (JsonNode item : items) {
            requireInteger(item, "mode", context);
        }
    }

    private static void requireInteger(JsonNode object, String field, DeserializationContext context) {
        if (object.hasNonNull(field) && !object.get(field).isIntegralNumber()) {
            context.reportInputMismatch(ProjectedVolumeDTO.class, "投影卷 %s 必须是十进制整数", field);
        }
    }
}

package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.system.PlatformComponentOperationMapper.ConsumerConfig;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/** 卸载前检查尚未生成集群资源的配置。按来源解释配置，拒绝解析失败，错误中只标出使用者。 */
final class ComponentUsage {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> CONFIG = new TypeReference<>() {};
    private static final Map<String, String> LABELS = Map.of("APPLICATION", "应用", "SERVICE", "应用服务",
            "MIDDLEWARE", "中间件");

    private ComponentUsage() {
    }

    static void check(List<ConsumerConfig> rows, BiPredicate<String, Map<String, Object>> dependsOnComponent) {
        if (rows == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无法核实平台配置，不能卸载");
        }
        for (ConsumerConfig row : rows) {
            if (row == null || row.source() == null || !LABELS.containsKey(row.source())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "平台配置来源不完整，不能卸载");
            }
            String location = LABELS.get(row.source()) + " " + row.namespace() + "/" + row.name();
            // 仅在内存中读取当前配置，失败时不展示解析器可能包含的字段或原始 JSON。
            if (uses(row, dependsOnComponent)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, location + " 仍在使用该组件，请先调整配置");
            }
        }
    }

    private static boolean uses(ConsumerConfig row, BiPredicate<String, Map<String, Object>> dependsOnComponent) {
        try {
            Map<String, Object> config = JSON.readValue(row.configuration(), CONFIG);
            return config == null || dependsOnComponent.test(row.source(), config);
        } catch (RuntimeException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "无法核实应用或中间件配置，不能卸载", failure);
        }
    }
}

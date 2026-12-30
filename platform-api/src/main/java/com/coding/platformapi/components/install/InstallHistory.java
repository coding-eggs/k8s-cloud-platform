package com.coding.platformapi.components.install;

import com.coding.data.models.system.PlatformComponentOperation;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/**
 * 分开保存生效记录和表单回填依据，失败尝试不能替代已生效配置。
 *
 * @param lastSuccess 最近一次有效的成功记录，未成功安装或已卸载时为空
 * @param baseline 优先取有效成功记录，否则取最近一次尝试
 * @param platformInputs 从回填快照中读取的 {@code __platform} 配置
 */
public record InstallHistory(PlatformComponentOperation lastSuccess, PlatformComponentOperation baseline,
                             Map<String, Object> platformInputs) {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Map<String, Object>>> SNAPSHOT_TYPE =
            new TypeReference<>() {};

    /**
     * 从已查出的记录中排除卸载和外部复用。先取最新成功记录再过滤，避免退回卸载前的版本。
     *
     * @param operation 原始成功或回填记录
     * @return 可以读取安装快照的记录，缺失或不适用时为空
     */
    public static PlatformComponentOperation installation(PlatformComponentOperation operation) {
        if (operation == null || "UNINSTALL".equals(operation.getAction()) || "REUSE".equals(operation.getAction())) {
            return null;
        }
        return operation;
    }

    /** 从选定的成功或尝试记录恢复平台输入，缺少记录或快照格式不兼容时返回空映射。 */
    public static Map<String, Object> platformInputsOf(PlatformComponentOperation last) {
        if (last == null) {
            return Map.of();
        }
        // 平台输入与按发布名存放的 Chart 参数分开读取，兼容未保存表单的旧记录。
        return parseSnapshot(last.getValuesSnapshot()).getOrDefault("__platform", Map.of());
    }

    /** 恢复快照中的发布参数和平台输入，空值或无法识别的旧格式按无记录处理。 */
    public static Map<String, Map<String, Object>> parseSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, SNAPSHOT_TYPE);
        } catch (Exception e) {
            // 旧格式（整段 ReleaseSpec 数组）解析不了：当没有历史值，别让升级因此失败
            return Map.of();
        }
    }

    @Override
    public String toString() {
        return "InstallHistory[hasSuccess=" + (lastSuccess != null) + "]";
    }
}

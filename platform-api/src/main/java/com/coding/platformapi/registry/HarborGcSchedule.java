package com.coding.platformapi.registry;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GET 返回的 job_parameters 是 JSON 字符串，PUT 只接受用户策略，连接信息由 Core 注入。
 *
 * @param schedule 垃圾回收调度配置
 * @param parameters 回收任务参数
 */
record HarborGcSchedule(Map<String, String> schedule, Map<String, Object> parameters) {

    /** 从仓库响应提取垃圾回收计划，空对象或 JSON 空值表示没有计划。 */
    static HarborGcSchedule parse(JsonNode response, JsonMapper json) {
        if (response.isNull() || (response.isObject() && response.isEmpty())) {
            return null;
        }
        JsonNode schedule = response.path("schedule");
        String type = schedule.path("type").asString("");
        if ("None".equals(type) || "Manual".equals(type)) {
            return null;
        }
        String cron = schedule.path("cron").asString("");
        if (!Set.of("Hourly", "Daily", "Weekly", "Custom").contains(type) || cron.isBlank()) {
            throw new IllegalArgumentException("无法识别 Harbor GC 周期");
        }
        JsonNode raw = response.path("job_parameters");
        // 兼容 job_parameters 直接返回对象和返回 JSON 字符串两种格式。
        JsonNode params = raw.isString() ? json.readTree(raw.asString()) : raw;
        if (!params.isObject() || !params.path("delete_untagged").isBoolean()) {
            throw new IllegalArgumentException("缺少 Harbor GC 清理策略");
        }
        Map<String, Object> policy = new LinkedHashMap<>();
        for (String key : List.of("delete_untagged", "delete_tag", "dry_run")) {
            if (params.has(key) && !params.path(key).isBoolean()) {
                throw new IllegalArgumentException("无效的 Harbor GC 清理选项");
            }
            policy.put(key, params.path(key).asBoolean(false));
        }
        // Harbor 用 0 表示默认并发，提交时只允许 1–10，默认值必须省略。
        if (params.has("workers")) {
            JsonNode workers = params.path("workers");
            if (!workers.isIntegralNumber() || !workers.canConvertToInt()
                    || workers.asInt() < 0 || workers.asInt() > 10) {
                throw new IllegalArgumentException("无效的 Harbor GC 并发数");
            }
            // 并发数为零时省略 workers，只有正数才写入策略。
            if (workers.asInt() > 0) {
                policy.put("workers", workers.asInt());
            }
        }
        return new HarborGcSchedule(Map.of("type", type, "cron", cron), policy);
    }
}

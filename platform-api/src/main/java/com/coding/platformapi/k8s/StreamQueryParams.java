package com.coding.platformapi.k8s;

import org.springframework.util.StringUtils;

import java.util.Map;

/**
 * Pod 详情和节点视图共用的日志查询参数。容器及实例选择独立于时间窗口，
 * 回看范围按 {@code sinceTime > tailLines > sinceSeconds} 的顺序取第一个有效值。
 */
final class StreamQueryParams {

    private StreamQueryParams() {}

    static void putLogOptions(Map<String, String> params, String container,
                              Integer sinceSeconds, String sinceTime, Integer tailLines, boolean previous) {
        // 只为上一次实例附加参数，当前实例保持原有查询和游标优先级。
        if (previous) {
            params.put("previous", "true");
        }
        if (StringUtils.hasText(container)) {
            params.put("container", container);
        }
        // sinceTime（增量轮询，取上次之后所有新行，不丢行）> tailLines（初始化回看最近 N 行，安静容器也不空）
        // > sinceSeconds（旧时间窗，保留兼容）；都不给 = 全量
        if (sinceTime != null) {
            params.put("sinceTime", sinceTime);
        } else if (tailLines != null) {
            params.put("tailLines", String.valueOf(tailLines));
        } else if (sinceSeconds != null) {
            params.put("sinceSeconds", String.valueOf(sinceSeconds));
        }
    }
}

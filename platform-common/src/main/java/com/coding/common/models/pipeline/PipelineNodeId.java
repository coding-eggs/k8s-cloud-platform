package com.coding.common.models.pipeline;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.regex.Pattern;

/** 画布节点 ID 同时用作 Tekton 任务名和运行记录的关联键，禁止自动改写。 */
public final class PipelineNodeId {
    private static final Pattern TASK_NAME = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");

    private PipelineNodeId() {
    }

    /** 预览、保存和运行前裁剪共用同一规则。显示名不受任务名限制。 */
    public static void validate(String id) {
        if (id == null || id.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "画布节点 id 不能为空");
        }
        if (!TASK_NAME.matcher(id).matches()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "节点 id 必须为 1 到 63 位小写字母、数字或连字符，首尾不能是连字符");
        }
    }
}

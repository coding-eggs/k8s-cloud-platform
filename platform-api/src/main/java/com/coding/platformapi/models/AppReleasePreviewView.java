package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 发布前预览。changes 是全部待发布改动，selected 标出本次勾选的；
 * requiredKeys 是勾选项引用了、却尚未发布也没勾选的服务；problems 非空时不能发布；
 * warnings 只是提示（如疑似明文凭据），永远不阻断发布。
 *
 * @param changes 发布变更明细
 * @param pendingKeys 待发布项的键
 * @param selectedKeys 已选项的键
 * @param requiredKeys 必须一并发布的键
 * @param addedObjects 新增资源对象
 * @param removedObjects 移除的资源对象
 * @param problems 阻断发布的问题
 * @param warnings 发布警告
 * @param commitMessages 关联的提交信息
 */
@Schema(description = "应用发布前的变更清单与检查结果")
public record AppReleasePreviewView(
        @Schema(description = "发布变更明细") List<Change> changes,
        @Schema(description = "待发布项的键") List<String> pendingKeys,
        @Schema(description = "已选项的键") List<String> selectedKeys,
        @Schema(description = "必须一并发布的键") List<String> requiredKeys,
        @Schema(description = "新增资源对象") List<String> addedObjects,
        @Schema(description = "移除的资源对象") List<String> removedObjects,
        @Schema(description = "阻断发布的问题") List<String> problems,
        @Schema(description = "发布警告") List<String> warnings,
        @Schema(description = "关联的提交信息") List<CommitMessage> commitMessages) {

    /**
     * 服务端按本次发布的镜像产物提取，确认发布时重新核对。
     *
     * @param sha 提交哈希
     * @param message 提交说明
     */
    @Schema(description = "本次发布关联的源码提交及说明")
    public record CommitMessage(
            @Schema(description = "提交哈希") String sha,
            @Schema(description = "提交说明") String message) {}

    /**
     * type：ADDED / CHANGED / DELETED；fields：CHANGED 时变化的字段名
     *
     * @param key 变更项的键
     * @param type 变更类型
     * @param fields 变动字段
     * @param fromImage 原镜像
     * @param toImage 新镜像
     */
    @Schema(name = "AppReleasePreviewChange", description = "单项发布变更的类型、字段和镜像变化")
    public record Change(
            @Schema(description = "变更项的键") String key,
            @Schema(description = "变更类型") String type,
            @Schema(description = "变动字段") List<String> fields,
            @Schema(description = "原镜像") String fromImage,
            @Schema(description = "新镜像") String toImage) {
    }
}

package com.coding.platformapi.models;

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
public record AppReleasePreviewView(List<Change> changes, List<String> pendingKeys, List<String> selectedKeys,
                                    List<String> requiredKeys, List<String> addedObjects,
                                    List<String> removedObjects, List<String> problems, List<String> warnings,
                                    List<CommitMessage> commitMessages) {

    /**
     * 服务端按本次发布的镜像产物提取，确认发布时重新核对。
     *
     * @param sha 提交哈希
     * @param message 提交说明
     */
    public record CommitMessage(String sha, String message) {}

    /**
     * type：ADDED / CHANGED / DELETED；fields：CHANGED 时变化的字段名
     *
     * @param key 变更项的键
     * @param type 变更类型
     * @param fields 变动字段
     * @param fromImage 原镜像
     * @param toImage 新镜像
     */
    public record Change(String key, String type, List<String> fields, String fromImage, String toImage) {
    }
}

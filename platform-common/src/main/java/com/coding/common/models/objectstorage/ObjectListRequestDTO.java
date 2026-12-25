package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 列对象（S3 ListObjectsV2 语义）。
 *
 * <p>分页用 {@code after}（上一页最后一个 key）而不是 continuationToken：控制台按 key 字典序翻页，
 * 无状态、便于重试。
 */
@Schema(description = "按对象键前缀分页列出存储对象的请求")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectListRequestDTO {
    @Schema(description = "集群标识")
    private String clusterId;
    @Schema(description = "服务地址")
    private String endpoint;
    @Schema(description = "存储桶名称")
    private String bucket;
    /** 前缀（"目录"浏览用；以 / 结尾表示进目录） */
    @Schema(description = "前缀（\"目录\"浏览用；以 / 结尾表示进目录）")
    private String prefix;
    /** 从哪个 key 之后开始（上一页最后一条） */
    @Schema(description = "从哪个 key 之后开始（上一页最后一条）")
    private String after;
    /** 每页条数，服务端夹在 1..1000 */
    @Schema(description = "每页条数，服务端夹在 1..1000")
    private Integer maxKeys;
    /**
     * 分组分隔符（一般传 "/"）：给了就按「目录」列 —— 当前层的文件进 items，
     * 下一层目录进 {@code folders}（S3 CommonPrefixes）；为空 = 递归列出所有 key（扁平）。
     */
    @Schema(description = "分组分隔符（一般传 \"/\"）：给了就按「目录」列")
    private String delimiter;
}

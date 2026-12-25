package com.coding.common.models.objectstorage;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 对象列表一页：items + 子目录 + 下一页游标（null = 已到末尾）。
 *
 * <p>{@code folders} 是 S3 的 CommonPrefixes（以分隔符结尾的「子目录」）：控制台按文件浏览器逐层下钻，
 * 只把当前层的文件放 items、下一层目录放 folders，而不是把整棵树拍平。
 */
@Schema(description = "对象、子目录与下一页查询令牌")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ObjectListResultDTO {
    @Schema(description = "对象列表")
    private List<ObjectListItemDTO> items;
    @Schema(description = "文件夹列表")
    private List<String> folders;
    @Schema(description = "下一页查询令牌")
    private String nextToken;
}

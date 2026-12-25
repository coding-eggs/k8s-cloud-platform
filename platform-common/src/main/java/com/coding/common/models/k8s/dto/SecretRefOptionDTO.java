package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** Secret 下拉候选项：命名空间 + 名称 + data keys（不含数据值） */
@Schema(description = "可供选择的 Secret 引用")
@Data
public class SecretRefOptionDTO {

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "可选的 Secret 名称")
    private String name;

    /** data 的 key 列表（排序后） */
    @Schema(description = "data 的 key 列表（排序后）")
    private List<String> keys;

}

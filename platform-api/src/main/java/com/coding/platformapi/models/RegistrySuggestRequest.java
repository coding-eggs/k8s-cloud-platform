package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 补全请求：用户在输入框里已有的**整串**。 */
@Schema(description = "根据已输入内容查询镜像补全候选项的请求")
@Data
public class RegistrySuggestRequest {

    @Schema(description = "输入框当前内容，如 harbor.example.com/proj/ap")
    private String imagePrefix;
}

package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** k8s-server → platform-api：合并后的清单 + 对象列表 + 问题（ERROR 阻断部署）。 */
@Schema(description = "应用清单渲染结果与校验信息")
@Data
public class AppRenderResultDTO {

    @Schema(description = "资源清单")
    private String manifest;

    @Schema(description = "渲染得到的资源对象")
    private List<AppObjectRefDTO> objects;

    @Schema(description = "渲染时发现的问题")
    private List<AppProblemDTO> problems;
}

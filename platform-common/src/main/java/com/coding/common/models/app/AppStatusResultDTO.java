package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** k8s-server → platform-api：每个对象一条状态。 */
@Schema(description = "应用关联资源的状态查询结果")
@Data
public class AppStatusResultDTO {

    @Schema(description = "各资源对象的状态")
    private List<AppObjectStatusDTO> objects;
}

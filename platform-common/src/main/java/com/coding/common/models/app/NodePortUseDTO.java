package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 集群里一个已占用的 nodePort：哪个 Service（命名空间 / 名称）占着哪个端口。 */
@Schema(description = "集群中已占用的 NodePort 及所属服务")
@Data
public class NodePortUseDTO {

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "占用端口的服务名称")
    private String name;

    @Schema(description = "节点端口")
    private Integer nodePort;
}

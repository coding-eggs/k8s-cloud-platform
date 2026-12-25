package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * platform-api → k8s-server：修改实例的鉴权口令（目前只有 Milvus 用）。
 *
 * <p>**旧口令不回传**：k8s-server 自己从鉴权 Secret 里读，平台不接触明文。
 */
@Schema(description = "中间件实例认证密码修改请求")
@Data
public class MiddlewarePasswordRequestDTO {

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "中间件产品编码")
    private String code;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "实例名称")
    private String name;

    @Schema(description = "实例标识")
    private String instanceId;

    /** 新口令（平台生成或用户填写） */
    @Schema(description = "新口令（平台生成或用户填写）")
    private String newPassword;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;
}

package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 改某个账号的口令（新口令留空 = 平台生成）。 */
@Schema(description = "中间件实例账号密码修改请求")
@Data
public class MiddlewareUserPasswordRequestDTO {

    @Schema(description = "实例标识")
    private String instanceId;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    @Schema(description = "实例名称")
    private String name;

    @Schema(description = "用户名")
    private String username;

    @Schema(description = "新密码")
    private String newPassword;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;
}

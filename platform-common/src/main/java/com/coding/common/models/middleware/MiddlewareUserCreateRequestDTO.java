package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** 新增实例账号（口令留空 = 平台生成，只在返回里给一次明文）。 */
@Schema(description = "中间件实例账号创建请求")
@Data
public class MiddlewareUserCreateRequestDTO {

    @Schema(description = "实例标识")
    private String instanceId;

    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** 实例名（CR/Secret 名都从它推导） */
    @Schema(description = "实例名（CR/Secret 名都从它推导）")
    private String name;

    @Schema(description = "用户名")
    private String username;

    @Schema(description = "密码")
    private String password;

    /** 预设角色：只读 / 读写 / 管理员（各家支持的不一样，由适配器声明） */
    @Schema(description = "预设角色：只读 / 读写 / 管理员（各家支持的不一样，由适配器声明）")
    private String role;

    /** 管理员代管轨的租户 */
    @Schema(description = "管理员代管轨的租户")
    private String tenantId;
}

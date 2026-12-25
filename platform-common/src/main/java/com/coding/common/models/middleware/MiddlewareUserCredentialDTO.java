package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 创建用户 / 改口令的**返回**：明文口令只在这里出现一次。
 *
 * <p>前端拿到后弹窗展示（可复制），关闭即丢：不写 store、不进 URL、刷新不保留。
 * 服务端不落库、不记日志、不进审计。
 */
@Schema(description = "创建账号或修改密码后返回的中间件凭据信息")
@Data
public class MiddlewareUserCredentialDTO {

    @Schema(description = "用户名")
    private String username;

    /** 明文口令：仅此一次 */
    @Schema(description = "明文口令：仅此一次")
    private String password;

    @Schema(description = "Secret 名称")
    private String secretName;

    @Schema(description = "Secret 中的数据键")
    private String secretKey;
}

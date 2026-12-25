package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 更新凭据。
 *
 * <p><b>{@code username} / {@code secret} 留空 = 保持不变</b>（逐字段）。这是「永不回显」的必然结果 ——
 * 表单里拿不到旧值，所以「空」只能解读为「不改」。
 *
 * <p><b>例外：{@code authType} 变更时必须重填</b> —— 密文是绑 authType 解释的 JSON，
 * 跨类型沿用会让旧 JSON 的语义对不上。
 */
@Schema(description = "连接凭据更新请求")
@Data
public class CredentialUpdateRequest {

    @Schema(description = "凭据标识")
    private String id;

    @Schema(description = "凭据名称")
    private String name;

    @Schema(description = "凭据类型")
    private String type;

    @Schema(description = "服务地址")
    private String endpoint;

    @Schema(description = "认证方式")
    private String authType;

    @Schema(description = "留空 = 保持不变")
    private String username;

    @Schema(description = "留空 = 保持不变")
    private String secret;

    @Schema(description = "描述信息")
    private String description;

    @Schema(description = "是否启用")
    private Boolean enabled;

    /**
     * 是否允许在流水线里使用这条连接。
     *
     * <p>⚠️ **缺省 = 保持不变**（与上面的 username/secret 同一条约定）：它是个**授权开关**，
     * 「没传」绝不能解读成「关掉」—— 那会让一次只改描述的保存悄悄撤销授权。
     * 要关掉就显式传 false。
     */
    @Schema(description = "是否允许在流水线里使用这条连接。**留空 = 保持不变**")
    private Boolean usableByPipelines;
}

package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 对一个 Secret 的引用（namespace + name）。
 *
 * <p>凭证只以引用形式进入表单与快照；密码永远不进 values / {@code __platform}。
 */
@Schema(description = "按命名空间和名称定位的 Secret 引用")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class SecretRef {
    @Schema(description = "命名空间名称")
    private String namespace;
    @Schema(description = "Secret 名称")
    private String name;
}

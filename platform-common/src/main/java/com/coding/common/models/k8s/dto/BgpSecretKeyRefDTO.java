package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * BGP 密码 Secret 引用（projectcalico.org/v3 {@code spec.password.secretKeyRef} /
 * {@code spec.nodeMeshPassword.secretKeyRef}）。只存引用，平台不读、不展示密文。
 */
@Schema(description = "BGP 认证密码所在的 Secret 数据键引用")
@Data
public class BgpSecretKeyRefDTO {

    /** Secret 名（节点 Pod 所在命名空间内） */
    @Schema(description = "Secret 名（节点 Pod 所在命名空间内）")
    private String name;

    /** Secret 命名空间 */
    @Schema(description = "Secret 命名空间")
    private String namespace;

    /** Secret 中的 key */
    @Schema(description = "Secret 中的 key")
    private String key;

}

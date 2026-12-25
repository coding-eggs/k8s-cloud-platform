package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** chart 引用（应用商店 / Operator 安装共用）。 */
@Schema(description = "Helm Chart 来源与版本引用")
@Data
public class ChartRefDTO {
    /** HARBOR（OCI）或 REPO（HTTP chart repo） */
    @Schema(description = "HARBOR（OCI）或 REPO（HTTP chart repo）")
    private String source;
    /** source=HARBOR 时是 oci:// 地址；否则是 repo URL */
    @Schema(description = "source=HARBOR 时是 oci:// 地址；否则是 repo URL")
    private String ref;
    @Schema(description = "Chart 名称")
    private String chartName;
    @Schema(description = "Chart 版本")
    private String version;
    /** 期望的 sha256（"sha256:..."）；空 = 不校验（管理员直装） */
    @Schema(description = "期望的 sha256（\"sha256:...\"）；空 = 不校验（管理员直装）")
    private String digest;
    @Schema(description = "用户名")
    private String username;
    @Schema(description = "密码")
    private String password;
}

package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/** ClusterTrustBundle 投影（把集群信任根的 CA bundle 以自动更新文件形式注入；name 与 signerName+labelSelector 互斥）。 */
@Data
@Schema(description = "ClusterTrustBundle 投影（把集群信任根的 CA bundle 以自动更新文件形式注入；name 与 signerName+labelSelector 互斥）")
public class ClusterTrustBundleProjectionDTO {

    @Schema(description = "按对象名选择单个 ClusterTrustBundle（与 signerName/labelSelector 互斥）")
    private String name;

    @Schema(description = "按签名者和 labelSelector 选择信任根，与 name 互斥")
    private String signerName;

    @Schema(description = "仅供 signerName 使用。省略时不匹配任何信任根，空对象 {} 匹配该签名者的全部信任根")
    private LabelSelectorDTO labelSelector;

    @Schema(description = "引用的 ClusterTrustBundle 不可用时是否不阻塞 Pod 启动")
    private Boolean optional;

    @Schema(description = "卷根目录下的相对写入路径")
    private String path;

}

package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/**
 * BGPConfiguration spec.prefixAdvertisements 单项（projectcalico.org/v3）：按前缀的宣告配置。
 */
@Schema(description = "BGP 前缀通告及关联社区")
@Data
public class BgpPrefixAdvertisementDTO {

    /** 目标 CIDR，如 {@code 10.48.0.0/16} */
    @Schema(description = "目标 CIDR，如 10.48.0.0/16")
    private String cidr;

    /** 附加的 community（communities 表中的名称或 {@code aa:nn}/{@code aa:nn:mm} 值） */
    @Schema(description = "附加的 community（communities 表中的名称或 aa:nn/aa:nn:mm 值）")
    private List<String> communities;

}

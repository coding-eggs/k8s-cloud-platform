package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import java.util.List;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * Calico IPPool DTO（projectcalico.org/v3，集群级 CRD，无命名空间）。
 * <p>全 cluster-scoped、admin client、平台侧（PLATFORM_SCOPE）纵深防御；端点走 k8s-server {@code /calico/ippool}。
 * name = RFC1123，创建后不可改（K8s 对象名）。字段为建模核心集，精确字段名以 tigera 文档为准。
 */
@Schema(description = "Calico IP 地址池配置与状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class IpoolDTO extends BaseResources {

    /** spec.cidr（必填），如 {@code 10.48.0.0/16} */
    @Schema(description = "spec.cidr（必填），如 10.48.0.0/16")
    private String cidr;

    /** spec.blockSize（可选，块前缀长度；null=Calico 默认 IPv4 /26、IPv6 /122） */
    @Schema(description = "spec.blockSize（可选，块前缀长度；null=Calico 默认 IPv4 /26、IPv6 /122）")
    private Integer blockSize;

    /** spec.nodeSelector（表达式列表，如 {@code projectcalico.org/node==worker}） */
    @Schema(description = "spec.nodeSelector（表达式列表，如 projectcalico.org/node==worker）")
    private List<String> nodeSelector;

    /** spec.natOutgoing（是否 NAT 出网） */
    @Schema(description = "spec.natOutgoing（是否 NAT 出网）")
    private Boolean natOutgoing;

    /** spec.disabled（禁用后不再分配新 IP） */
    @Schema(description = "spec.disabled（禁用后不再分配新 IP）")
    private Boolean disabled;

    /** spec.ipv4hierarchicalPortAllocation（IPv4 分层端口分配，BGP 场景） */
    @Schema(description = "spec.ipv4hierarchicalPortAllocation（IPv4 分层端口分配，BGP 场景）")
    private Boolean ipv4hierarchicalPortAllocation;

    /** spec.blocks（可选，指定使用的块 CIDR 列表） */
    @Schema(description = "spec.blocks（可选，指定使用的块 CIDR 列表）")
    private List<String> blocks;

    /** status.conditions（只读） */
    @Schema(description = "status.conditions（只读）")
    private List<ConditionDTO> conditions;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/calico/ippool";
    }

}

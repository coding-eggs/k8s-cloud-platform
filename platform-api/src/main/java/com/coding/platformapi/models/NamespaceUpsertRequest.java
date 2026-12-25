package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/** 命名空间创建/更新：集群 + 名称 + 描述 + 标签 + Calico 绑定池。 */
@Data
@Schema(description = "命名空间创建/更新：集群 + 名称 + 描述 + 标签 + Calico 绑定池")
public class NamespaceUpsertRequest {

    @Schema(description = "集群id", requiredMode = Schema.RequiredMode.REQUIRED)
    private String clusterId;

    @Schema(description = "命名空间名（创建必填且不可变；更新定位用）", requiredMode = Schema.RequiredMode.REQUIRED)
    private String name;

    @Schema(description = "描述（存 metadata.annotations[\"description\"]；空=清空）")
    private String description;

    @Schema(description = "标签")
    private Map<String, String> labels;

    @Schema(description = "Calico 绑定 IPv4 地址池名列表（空/不传=默认分配）")
    private List<String> ipv4Pools;

    @Schema(description = "Calico 绑定 IPv6 地址池名列表（空/不传=默认分配）")
    private List<String> ipv6Pools;

    @Schema(description = "Istio ambient 数据面模式 → label istio.io/dataplane-mode；ambient / none；空串=移除该标签（跟随集群默认）；不传=不改动")
    private String dataplaneMode;

    @Schema(description = "Istio L7 waypoint → label istio.io/use-waypoint；值 = 本命名空间 waypoint Gateway 名 或 none；空串=移除该标签；不传=不改动")
    private String useWaypoint;
}
